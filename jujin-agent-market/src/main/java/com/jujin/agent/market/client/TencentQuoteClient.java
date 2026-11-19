package com.jujin.agent.market.client;

import com.jujin.agent.storage.DataUtils;

import com.jujin.agent.storage.Market;

import com.jujin.agent.storage.StockIdentity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.stream.Collectors;

/**
 * Fetches real-time quotes from Tencent Finance HTTP API — multi-market (CN/US/HK).
 * Zero auth, batch-capable, GBK-encoded responses.
 *
 * <p>URL format: {@code https://qt.gtimg.cn/q=sh600519,usAAPL,r_hk00700}
 * (comma-separated, cross-market batching supported).
 */
public final class TencentQuoteClient {

    private static final String URL_PREFIX = "https://qt.gtimg.cn/q=";
    private static final Charset GBK = Charset.forName("GBK");

    private static final Logger LOG = LoggerFactory.getLogger(TencentQuoteClient.class);

    /** 腾讯行情源规则：读超时 8s、30 req/s 限流（请求内不再散落超时数值）。 */
    static {
    }


    public TencentQuoteClient() {}

    // ═══════════════════════════════════════════════════════════════
    // Public API
    // ═══════════════════════════════════════════════════════════════

    /** Fetch a single quote. Auto-detects market from code format. */
    public GlobalQuote fetchOne(String code) throws IOException, InterruptedException {
        return fetchOne(StockIdentity.of(code, Market.detect(code)));
    }

    /** Fetch a single quote. */
    public GlobalQuote fetchOne(StockIdentity stock) throws IOException, InterruptedException {
        var results = fetch(List.of(stock.code()), stock.market());
        return results.getOrDefault(stock.code(), null);
    }

    /** Batch fetch — auto-detect market from each code. */
    public Map<String, GlobalQuote> fetch(List<String> codes) throws IOException, InterruptedException {
        return fetch(codes, null);
    }

    /** Batch fetch for a known market (pass null to auto-detect per code). */
    public Map<String, GlobalQuote> fetch(List<String> codes, Market market) throws IOException, InterruptedException {
        if (codes.isEmpty()) return Map.of();
        String q = codes.stream()
            .map(c -> tencentSymbol(c, market != null ? market : Market.detect(c)))
            .collect(Collectors.joining(","));
        var req = HttpRequest.newBuilder().uri(URI.create(URL_PREFIX + q))
            .GET().build();
        var resp = HttpExecutor.send(req, HttpResponse.BodyHandlers.ofString(GBK));
        return parse(resp.body(), codes, market);
    }

    /**
     * 按**带市场前缀的符号**直取（如 `sh000001`、`sz399001`、`sz399006`）。
     *
     * <p>为什么需要单独一个入口：`fetch(codes)` 会按首位数字推断市场，
     * 而 `000001` 在深市是**平安银行**、沪市才是**上证指数** —— 指数必须显式给前缀，
     * 否则会静默取到另一只标的（实测：简报里"上证指数 11.81"其实是平安银行股价）。
     *
     * @return code（不含前缀）→ 报价
     */
    public Map<String, GlobalQuote> fetchBySymbols(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) return Map.of();
        try {
            var req = HttpRequest.newBuilder(URI.create(URL_PREFIX + String.join(",", symbols)))
                .GET().build();
            var resp = HttpExecutor.send(req, HttpResponse.BodyHandlers.ofString(GBK));
            return parse(resp.body(), List.of(), null);
        } catch (Exception e) {
            return Map.of();
        }
    }

    /**
     * 取最近 N 个交易日的**日线量与日期**（在线，不依赖本地库）。
     *
     * <p>用途：简报里的"量比"= 当日量 ÷ 近 5 日均量。挂本地 `bars` 会让简报
     * **依赖采集状态**（新装系统/未采到就没有）；而简报本来就该"有网就能出"。
     *
     * @return 升序 (日期, 量)；取不到返回空
     */
    public java.util.List<String[]> fetchDailyVolumes(String code, Market market, int days) {
        String symbol = tencentSymbol(code, market == null ? Market.CN : market);
        String url = "https://ifzq.gtimg.cn/appstock/app/fqkline/get?param="
            + symbol + ",day,,," + Math.max(days + 2, 8) + ",";
        try {
            var req = HttpRequest.newBuilder(URI.create(url)).GET().build();
            var resp = HttpExecutor.send(req, HttpResponse.BodyHandlers.ofString());
            var root = com.jujin.freeway.commons.json.JsonUtils.parseObject(resp.body());
            if (root == null) return java.util.List.of();
            var data = root.getObject("data");
            if (data == null) return java.util.List.of();
            var node = data.getObject(symbol);
            if (node == null) return java.util.List.of();
            var arr = node.getArray("day");
            if (arr == null) arr = node.getArray("qfqday");
            if (arr == null) return java.util.List.of();
            var out = new java.util.ArrayList<String[]>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                var line = arr.getArray(i);
                if (line == null || line.size() < 6) continue;
                out.add(new String[]{line.getString(0), line.getString(5)});
            }
            return out;
        } catch (Exception e) {
            return java.util.List.of();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Parsing
    // ═══════════════════════════════════════════════════════════════

    Map<String, GlobalQuote> parse(String body, List<String> codes, Market explicitMarket) {
        Map<String, GlobalQuote> results = new LinkedHashMap<>();
        String[] lines = body.split(";\\s*\\r?\\n");
        for (String line : lines) {
            if (line.isBlank() || !line.contains("~")) continue;
            line = line.strip();
            Matcher m = DataUtils.QUOTED.matcher(line);
            if (!m.find()) continue;
            String[] f = m.group(1).split("~");
            if (f.length < 30) continue;

            Market market = explicitMarket;
            String code;
            if (market == null) {
                // Detect from the Tencent symbol prefix in the response key
                int eq = line.indexOf('=');
                String key = eq > 0 ? line.substring(0, eq).strip() : "";
                code = f.length > 2 ? f[2].strip() : "";
                market = Market.detect(code);
            } else {
                code = f.length > 2 ? f[2].strip() : "";
            }
            if (code.isBlank()) continue;

            try {
                GlobalQuote q = (market == Market.CN)
                    ? parseCn(code, f) : parseGlobal(code, market, f);
                if (q != null) results.put(TickerNormalizer.normalize(code, market), q);
            } catch (Exception e) {
                LOG.debug("Failed to parse Tencent quote line for {}: {}", code, e.getMessage());
            }
        }
        return results;
    }

    /** Parse A-share format (50+ fields, different field layout). */
    private GlobalQuote parseCn(String code, String[] f) {
        return GlobalQuote.builder(StockIdentity.of(code, Market.CN))
            .name(DataUtils.field(f, 1))
            .curPrice(DataUtils.bd(f, 3)).lastClose(DataUtils.bd(f, 4))
            .open(DataUtils.bd(f, 5)).high(DataUtils.bd(f, 33)).low(DataUtils.bd(f, 34))
            // 字段 37 是**万元**（实测：茅台 619953 万元 ↔ 换手0.34%×市值18163亿≈61.8亿）。
            // 在解析处一次性换成元，避免每个消费方各自猜单位（成交量已经踩过一次跨板块混用）。
            .volume(lngSafe(f, 6)).amount(yuanWan(DataUtils.bd(f, 37)))
            .pe(DataUtils.bd(f, 39)).pb(DataUtils.bd(f, 46))
            .totalValue(DataUtils.bd(f, 45)).circulateValue(DataUtils.bd(f, 44))
            .turnover(dblSafe(f, 38))
            .highLimit(DataUtils.bd(f, 47)).lowLimit(DataUtils.bd(f, 48))
            .changePct(DataUtils.bd(f, 32))
            .timestamp(Instant.now()).source("tencent")
            .build();
    }

    /**
     * 成交量宽松解析：港股返回的是 {@code "66487361.0"}（带小数），
     * {@link Long#parseLong} 会抛异常把整条行情丢掉。
     */
    private static long lngSafe(String[] f, int i) {
        String v = DataUtils.field(f, i);
        if (v.isEmpty()) return 0;
        try { return Long.parseLong(v); }
        catch (NumberFormatException e) {
            try { return new java.math.BigDecimal(v).longValue(); }
            catch (RuntimeException e2) { return 0; }
        }
    }

    /** 非数字/越界字段返回 null —— 上游常塞币种、类型文本占位。 */
    private static java.math.BigDecimal bdSafe(String[] f, int i) {
        try { return DataUtils.bd(f, i); } catch (RuntimeException e) { return null; }
    }

    /** 非数字/越界字段返回 0.0（如停牌股的换手率为空）。 */
    private static double dblSafe(String[] f, int i) {
        String v = DataUtils.field(f, i);
        if (v.isEmpty()) return 0;
        try { return Double.parseDouble(v); } catch (NumberFormatException e) { return 0; }
    }

    /** 万元 → 元（null 透传）。 */
    private static java.math.BigDecimal yuanWan(java.math.BigDecimal wan) {
        return wan == null ? null : wan.multiply(java.math.BigDecimal.valueOf(10000));
    }

    /** Parse US/HK format (71-78 fields, same layout). */
    private GlobalQuote parseGlobal(String code, Market market, String[] f) {
        return GlobalQuote.builder(StockIdentity.of(code, market))
            .name(DataUtils.field(f, 1))
            .curPrice(DataUtils.bd(f, 3)).lastClose(DataUtils.bd(f, 4))
            .open(DataUtils.bd(f, 5)).volume(lngSafe(f, 6))
            .high(DataUtils.bd(f, 33)).low(DataUtils.bd(f, 34))
            // 35/36 是**币种与成交量**：以前当 52 周高低，非数字会抛异常把整条行情丢掉
            // （US/HK 的腾讯兜底因此长期静默返回空）。52 周高低在 48/49。
            .high52w(bdSafe(f, 48)).low52w(bdSafe(f, 49))
            .changePct(DataUtils.bd(f, 32))
            .marketCap(bdSafe(f, 44))
            // 39 是市盈率(TTM)；53 是市值、56 是 "GP" 之类的类型文本 —— 都不是 PE/PB。
            // 该接口没有可靠的 PB 字段，宁可为 null 也不填错。
            .pe(bdSafe(f, 39))
            .timestamp(Instant.now()).source("tencent")
            .build();
    }

    // ═══════════════════════════════════════════════════════════════
    // Symbol mapping
    // ═══════════════════════════════════════════════════════════════

    static String tencentSymbol(String code, Market market) {
        return switch (market) {
            case US -> "us" + code.toUpperCase(Locale.ROOT);
            case HK -> "r_hk" + code;
            case CN -> TickerNormalizer.qualified(code);
        };
    }
}
