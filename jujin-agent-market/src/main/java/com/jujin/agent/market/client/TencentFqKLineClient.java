package com.jujin.agent.market.client;

import com.jujin.agent.storage.Market;

import com.jujin.agent.storage.KLineBar;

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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.jujin.agent.storage.port.FactorPoint;

/**
 * 腾讯前复权日 K 客户端 — {@code https://ifzq.gtimg.cn/appstock/app/fqkline/get}。
 *
 * <p>支持三种口径：
 * <ul>
 *   <li>{@code fq=qfq} 前复权（历史连续价，现有调用）</li>
 *   <li>{@code fq=hfq} 后复权（方案 A：复权因子推导用）</li>
 *   <li>{@code day} 不复权真实价（方案 A：K 线存储用，永不漂移）</li>
 * </ul>
 *
 * <p>腾讯接口单次最多返回约 700 条，本客户端以 700 条为窗口从 end 向前分页，
 * 直到覆盖 [start, end]。各页基准一致。
 *
 * <p>列顺序: [date, open, close, high, low, volume]（腾讯 kline 特有）。
 */
public final class TencentFqKLineClient {

    private static final String FQ_URL =
        "https://ifzq.gtimg.cn/appstock/app/fqkline/get";
    private static final String KLINE_URL =
        "https://ifzq.gtimg.cn/appstock/app/kline/kline";
    private static final int PAGE = 700;
    private static final Logger LOG = LoggerFactory.getLogger(TencentFqKLineClient.class);

    /** 腾讯 kline 仅返回 OHLCV 6 列，无成交额 → amount 用 volume×VWAP 估算（流动性判断够用）。
     *  腾讯 volume 单位为手（1手=100股），须 ×100 换算为股再乘均价。 */
    public record TencentFqKLine(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                                 BigDecimal close, long volume) implements KLineBar {
        @Override
        public BigDecimal amount() {
            BigDecimal vwap = open.add(high).add(low).add(close).divide(BigDecimal.valueOf(4));
            return vwap.multiply(BigDecimal.valueOf(volume * 100));
        }
    }

    /** 复权因子推导结果（供 AdjFactorStore 存储）。 */

    /** 前复权（现有调用，历史连续价）。 */
    public List<TencentFqKLine> fetch(String code, Market market, LocalDate start, LocalDate end)
            throws IOException, InterruptedException {
        return fetchPaged(TickerNormalizer.qualified(code), "qfq", start, end, false);
    }

    /** 不复权真实价（方案 A 存储源）。 */
    public List<TencentFqKLine> fetchRaw(String code, Market market, LocalDate start, LocalDate end)
            throws IOException, InterruptedException {
        return fetchPaged(TickerNormalizer.qualified(code), "day", start, end, false);
    }

    /**
     * 严格版 {@link #fetchRaw}：HTTP 非 200 抛 {@link IOException}，而不是返回空列表。
     *
     * <p>回填必须区分“这只票在该窗口没有历史（未上市/停牌）”与“数据源暂时不可用”。
     * 旧方法对非 200 返回空，调用方会把 429/5xx 当成空历史静默跳过 —— 这正是窗口回填
     * 不能接受的假阴性。旧方法语义保持不变，避免影响既有采集链路。
     */
    public List<TencentFqKLine> fetchRawStrict(String code, Market market,
                                               LocalDate start, LocalDate end)
            throws IOException, InterruptedException {
        return fetchPaged(TickerNormalizer.qualified(code), "day", start, end, true);
    }

    /**
     * 指数日线（不复权——指数无除权）。symbol 为<b>完整腾讯符号</b>（如 sh000905、
     * sz399006），不走 {@link TickerNormalizer#qualified}——指数代码 000xxx 属上证，
     * 普通股票前缀规则会误判为深市。
     */
    public List<TencentFqKLine> fetchIndexDaily(String symbol, LocalDate start, LocalDate end)
            throws IOException, InterruptedException {
        return fetchPaged(symbol, "day", start, end, false);
    }



    private List<TencentFqKLine> fetchPaged(String symbol, String mode, LocalDate start, LocalDate end,
                                            boolean strict)
            throws IOException, InterruptedException {
        Map<LocalDate, TencentFqKLine> byDate = new LinkedHashMap<>();
        LocalDate windowEnd = end;
        int guard = 0;
        while (windowEnd != null && !windowEnd.isBefore(start) && guard++ < 60) {
            var page = fetchWindow(symbol, mode, start, windowEnd, strict);
            if (page.isEmpty()) break;
            for (var k : page) byDate.put(k.date(), k);
            LocalDate earliest = page.get(0).date();
            if (earliest.isBefore(start)) break;
            windowEnd = earliest.minusDays(1);
        }
        var sorted = new ArrayList<>(byDate.values());
        sorted.sort(java.util.Comparator.comparing(TencentFqKLine::date));
        return List.copyOf(sorted);
    }

    private List<TencentFqKLine> fetchWindow(String symbol, String mode, LocalDate start, LocalDate end,
                                             boolean strict)
            throws IOException, InterruptedException {
        boolean fqMode = "qfq".equals(mode) || "hfq".equals(mode);
        String url = fqMode ? FQ_URL : KLINE_URL;
        String param = symbol + ",day," + start + "," + end + "," + PAGE + (fqMode ? "," + mode : "");
        var req = HttpRequest.newBuilder()
            .uri(URI.create(url + "?param=" + param))
            .timeout(Duration.ofSeconds(15))
            .header("Referer", "https://gu.qq.com/")
            .header("User-Agent", "Mozilla/5.0")
            .GET().build();
        var resp = HttpExecutor.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            LOG.debug("TencentFqKLine {} {} returned HTTP {}", symbol, mode, resp.statusCode());
            if (strict) {
                throw new IOException("Tencent kline " + symbol + " 返回 HTTP "
                    + resp.statusCode());
            }
            return List.of();
        }
        return parse(resp.body(), symbol, mode);
    }

    /** 腾讯 kline 返回列序: [date, open, close, high, low, volume]。 */
    private List<TencentFqKLine> parse(String body, String symbol, String mode) {
        JsonObject root = JsonUtils.parseObject(body);
        if (root == null) return List.of();
        Integer code = root.getInt("code");
        if (code == null || code != 0) return List.of();
        JsonObject data = root.getObject("data");
        if (data == null) return List.of();
        JsonObject stock = data.getObject(symbol);
        if (stock == null) return List.of();
        String key = "day";
        if ("qfq".equals(mode)) key = "qfqday";
        else if ("hfq".equals(mode)) key = "hfqday";
        JsonArray rows = stock.getArray(key);
        if (rows == null) rows = stock.getArray("day");
        if (rows == null) return List.of();

        List<TencentFqKLine> lines = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            JsonArray r = rows.getArray(i);
            if (r == null || r.size() < 6) continue;
            try {
                lines.add(new TencentFqKLine(
                    LocalDate.parse(r.getString(0)),
                    new BigDecimal(r.getString(1)),
                    new BigDecimal(r.getString(3)),
                    new BigDecimal(r.getString(4)),
                    new BigDecimal(r.getString(2)),
                    (long) Double.parseDouble(r.getString(5))
                ));
            } catch (Exception e) {
                LOG.warn("TencentFqKLine parse row failed: {}", e.getMessage());
            }
        }
        return List.copyOf(lines);
    }
}
