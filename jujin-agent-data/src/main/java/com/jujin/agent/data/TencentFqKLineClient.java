package com.jujin.agent.data;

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

/**
 * 腾讯前复权日 K 客户端 — {@code https://ifzq.gtimg.cn/appstock/app/fqkline/get}。
 *
 * <p>参数 {@code fq=qfq} 返回前复权连续价（无除权缺口），历史收益率口径正确，
 * 与回测引擎（无送转股数调整）匹配。腾讯接口单次最多返回约 700 条，
 * 本客户端以 700 条为窗口从 end 向前分页，直到覆盖 [start, end]。
 * 各页 qfq 均相对最新交易日复权，基准一致。
 *
 * <p>列顺序: [date, open, close, high, low, volume]（腾讯 fqkline 特有）。
 */
public final class TencentFqKLineClient {

    private static final String URL =
        "https://ifzq.gtimg.cn/appstock/app/fqkline/get";
    private static final int PAGE = 700;
    private static final Logger LOG = LoggerFactory.getLogger(TencentFqKLineClient.class);

    /** 腾讯 fqkline 仅返回 OHLCV 6 列，无成交额 → amount 用 volume×VWAP 估算（流动性判断够用）。
     *  腾讯 volume 单位为手（1手=100股），须 ×100 换算为股再乘均价。 */
    public record TencentFqKLine(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                                 BigDecimal close, long volume) implements KLineBar {
        @Override
        public BigDecimal amount() {
            BigDecimal vwap = open.add(high).add(low).add(close).divide(BigDecimal.valueOf(4));
            return vwap.multiply(BigDecimal.valueOf(volume * 100));
        }
    }

    public List<TencentFqKLine> fetch(String code, Market market, LocalDate start, LocalDate end)
            throws IOException, InterruptedException {
        String symbol = TickerNormalizer.qualified(code);
        Map<LocalDate, TencentFqKLine> byDate = new LinkedHashMap<>();
        LocalDate windowEnd = end;
        int guard = 0;
        while (windowEnd != null && !windowEnd.isBefore(start) && guard++ < 60) {
            var page = fetchWindow(symbol, start, windowEnd);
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

    private List<TencentFqKLine> fetchWindow(String symbol, LocalDate start, LocalDate end)
            throws IOException, InterruptedException {
        String param = symbol + ",day," + start + "," + end + "," + PAGE + ",qfq";
        var req = HttpRequest.newBuilder()
            .uri(URI.create(URL + "?param=" + param))
            .timeout(Duration.ofSeconds(15))
            .header("Referer", "https://gu.qq.com/")
            .header("User-Agent", "Mozilla/5.0")
            .GET().build();
        var resp = HttpExecutor.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            LOG.debug("TencentFqKLine {} returned HTTP {}", symbol, resp.statusCode());
            return List.of();
        }
        return parse(resp.body(), symbol);
    }

    /** 腾讯 fqkline 返回列序: [date, open, close, high, low, volume]。 */
    private List<TencentFqKLine> parse(String body, String symbol) {
        JsonObject root = JsonUtils.parseObject(body);
        if (root == null) return List.of();
        Integer code = root.getInt("code");
        if (code == null || code != 0) return List.of();
        JsonObject data = root.getObject("data");
        if (data == null) return List.of();
        JsonObject stock = data.getObject(symbol);
        if (stock == null) return List.of();
        JsonArray rows = stock.getArray("qfqday");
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
