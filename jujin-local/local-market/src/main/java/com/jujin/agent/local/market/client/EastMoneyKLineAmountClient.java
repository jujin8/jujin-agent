package com.jujin.agent.local.market.client;

import com.jujin.agent.market.client.HttpExecutor;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 东方财富 K 线成交额客户端 — {@code push2his.eastmoney.com/api/qt/stock/kline/get}。
 *
 * <p><b>字段级源组合（方案 A 组合口径）</b>：腾讯日 K 仅返回 OHLCV 6 列无成交额，
 * 本客户端补充东财真实成交额（f57，元）——与腾讯 volume（手）口径一致（实测同日期
 * 两源 volume 完全吻合），直接回填 K 线 amount 字段替代 volume×VWAP 估算。
 *
 * <p>口径：{@code klt=101}（日线）+ {@code fqt=0}（不复权真实价）——与 KlineStore
 * 存储的真实价对齐，成交额本身不复权。
 *
 * <p><b>已知限制</b>：push2his 子域被 CDN 间歇性拦截（HTTP 000/403），调用方必须
 * 降级（保留腾讯估算 amount），本客户端在失败时返回空 Map 不抛异常阻断。
 */
public final class EastMoneyKLineAmountClient implements KLineAmountSource {

    private static final String URL =
        "https://push2his.eastmoney.com/api/qt/stock/kline/get";
    private static final int PAGE = 1000;
    private static final DateTimeFormatter FMT = DateTimeFormatter.BASIC_ISO_DATE;
    private static final Logger LOG = LoggerFactory.getLogger(EastMoneyKLineAmountClient.class);

    /**
     * 拉取某 A 股 [start, end] 区间每日真实成交额（元），不复权口径。
     *
     * <p>失败（CDN 拦截/解析异常）返回空 Map，调用方自行降级。
     */
    public Map<LocalDate, BigDecimal> fetchAmounts(String code, LocalDate start, LocalDate end)
            throws IOException, InterruptedException {
        var amounts = new LinkedHashMap<LocalDate, BigDecimal>();
        LocalDate pageEnd = end;
        while (true) {
            String qs = "secid=" + secid(code)
                + "&fields1=f1,f2,f3,f4,f5,f6"
                + "&fields2=f51,f52,f53,f54,f55,f56,f57"
                + "&klt=101&fqt=0"
                + "&beg=" + FMT.format(start) + "&end=" + FMT.format(pageEnd)
                + "&lmt=" + PAGE;
            var req = HttpRequest.newBuilder()
                .uri(URI.create(URL + "?" + qs))
                .timeout(Duration.ofSeconds(15))
                .header("Referer", "https://quote.eastmoney.com/")
                .header("User-Agent", "Mozilla/5.0")
                .GET().build();
            HttpResponse<String> resp;
            try {
                resp = HttpExecutor.send(req, HttpResponse.BodyHandlers.ofString());
            } catch (IOException | InterruptedException e) {
                LOG.debug("EastMoneyKLineAmount {} unreachable: {}", code, e.getMessage());
                return Map.of();
            }
            if (resp.statusCode() != 200) {
                LOG.debug("EastMoneyKLineAmount {} HTTP {}", code, resp.statusCode());
                break;
            }
            var page = parse(resp.body());
            if (page.isEmpty()) break;
            amounts.putAll(page);
            if (page.size() < PAGE) break;
            pageEnd = Collections.min(page.keySet()).minusDays(1);
        }
        return amounts;
    }

    /** 解析 klines 行（fields2 顺序: date,open,close,high,low,volume,amount → amount 在 index 6）。 */
    public Map<LocalDate, BigDecimal> parse(String body) {
        JsonObject root = JsonUtils.parseObject(body);
        if (root == null) return Map.of();
        JsonObject data = root.getObject("data");
        if (data == null) return Map.of();
        JsonArray klines = data.getArray("klines");
        if (klines == null) return Map.of();

        var out = new LinkedHashMap<LocalDate, BigDecimal>();
        for (int i = 0; i < klines.size(); i++) {
            String line = klines.getString(i);
            if (line == null) continue;
            String[] cols = line.split(",");
            if (cols.length < 7) continue;
            try {
                LocalDate d = LocalDate.parse(cols[0]);
                double amt = Double.parseDouble(cols[6]);
                if (amt > 0) out.put(d, BigDecimal.valueOf(amt));
            } catch (Exception e) {
                LOG.debug("EastMoneyKLineAmount parse row: {}", e.getMessage());
            }
        }
        return out;
    }

    /** 东财 secid：沪市（6 开头，含科创板 688/689）前缀 1.，深市/北交（0/3/4/8 开头）前缀 0.。 */
    public static String secid(String code) {
        if (code.startsWith("6")) return "1." + code;
        return "0." + code;
    }
}
