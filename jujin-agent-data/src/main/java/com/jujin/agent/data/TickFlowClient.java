package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * Fetches daily/weekly/monthly K-line from TickFlow API.
 *
 * <p>Free tier ({@code free-api.tickflow.org}) requires no API key and provides
 * daily/weekly/monthly K-line + instrument info for CN/US/HK markets.
 * Paid tier ({@code api.tickflow.org}) adds intraday, depth, real-time quotes,
 * and financials — set {@code TICKFLOW_API_KEY} env var to enable.
 */
public final class TickFlowClient {

    private static final Logger LOG = LoggerFactory.getLogger(TickFlowClient.class);
    private static final ZoneId UTC = ZoneOffset.UTC;

    /** TickFlow 源规则：读超时 12s、20 req/s 限流。 */
    static {
        HttpExecutor.register("tickflow.org", HttpExecutor.SourceRules.defaults()
            .withTimeout(Duration.ofSeconds(12)).withBackoff(500).withRate(20));
    }

    private final String baseUrl;
    private final String apiKey;

    /** 无参构造（非 IoC 环境使用）— sysprop/env/FREEWAY_ 前缀级联。 */
    public TickFlowClient() {
        this(resolveTickflow("TICKFLOW_BASE_URL", "https://free-api.tickflow.org"),
             resolveTickflow("TICKFLOW_API_KEY", null));
    }

    private static String resolveTickflow(String key, String def) {
        String v = System.getProperty(key);
        if (v == null || v.isBlank()) v = System.getProperty("FREEWAY_" + key);
        if (v == null || v.isBlank()) v = System.getenv(key);
        if (v == null || v.isBlank()) v = System.getenv("FREEWAY_" + key);
        return (v == null || v.isBlank()) ? def : v;
    }

    /** IoC 注入构造（Freeway 容器管理）。 */
    @Inject
    public TickFlowClient(
            @Value("${TICKFLOW_BASE_URL:https://free-api.tickflow.org}") String baseUrl,
            @Value("${TICKFLOW_API_KEY:}") String apiKey) {
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
    }

    /** A single K-line bar from TickFlow. */
    public record TickFlowKLine(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                                BigDecimal close, long volume, BigDecimal amount) implements KLineBar {}

    /**
     * Fetch K-line data for a single symbol.
     *
     * @param code   canonical code (e.g. "600519", "AAPL", "00700")
     * @param market target market
     * @param period TickFlow period string: "1d", "1w", "1M"
     * @param count  number of bars (max 10000)
     */
    public List<TickFlowKLine> fetch(String code, Market market, String period, int count)
            throws IOException, InterruptedException {
        String symbol = TickerNormalizer.toTickFlow(code, market);
        String url = baseUrl + "/v1/klines?symbol=" + symbol
            + "&period=" + period + "&count=" + Math.min(count, 10000);
        var req = requestBuilder(url).GET().build();
        var resp = HttpExecutor.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            LOG.debug("TickFlow {} returned HTTP {}", symbol, resp.statusCode());
            return List.of();
        }
        return parseKlineResponse(resp.body());
    }

    private HttpRequest.Builder requestBuilder(String url) {
        var builder = HttpRequest.newBuilder()
            .uri(URI.create(url));
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("x-api-key", apiKey);
        }
        return builder;
    }

    /** Parse TickFlow columnar JSON into TickFlowKLine list. */
    private List<TickFlowKLine> parseKlineResponse(String body) {
        try {
            JsonObject root = JsonUtils.parseObject(body);
            if (root == null) return List.of();
            JsonObject data = root.getObject("data");
            if (data == null) return List.of();

            JsonArray timestamps = data.getArray("timestamp");
            JsonArray opens = data.getArray("open");
            JsonArray highs = data.getArray("high");
            JsonArray lows = data.getArray("low");
            JsonArray closes = data.getArray("close");
            JsonArray volumes = data.getArray("volume");
            JsonArray amounts = data.getArray("amount");

            if (timestamps == null || opens == null) return List.of();

            int n = timestamps.size();
            List<TickFlowKLine> bars = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                long epochMs = timestamps.getLong(i);
                // TickFlow 免费源 bar 日期滞后真实交易日 1 天（含周末 bar，实为下一交易日数据）：
                // 工作日 bar 滞后 1 天、周末 bar 承载下一交易日数据，统一 +1 校准后即真实交易日序列。
                LocalDate date = Instant.ofEpochMilli(epochMs).atZone(UTC).toLocalDate().plusDays(1);
                bars.add(new TickFlowKLine(
                    date,
                    bd(opens, i), bd(highs, i), bd(lows, i), bd(closes, i),
                    volumes != null ? volumes.getLong(i) : 0L,
                    amounts != null ? bd(amounts, i) : BigDecimal.ZERO
                ));
            }
            return List.copyOf(bars);
        } catch (Exception e) {
            LOG.debug("TickFlow parse error: {}", e.getMessage());
            return List.of();
        }
    }

    private static BigDecimal bd(JsonArray arr, int i) {
        if (arr == null || i >= arr.size()) return BigDecimal.ZERO;
        try { return arr.getBigDecimal(i); } catch (Exception e) { return BigDecimal.ZERO; }
    }
}
