package com.jujin.agent.cli;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Typed API client for the jujin-agent backend.
 * Each method returns strongly-typed DTO Records instead of raw JSON strings.
 */
public final class ApiClient {

    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10)).build();

    private ApiClient() {}

    // ── HTTP helpers ──────────────────────────────────────────────

    /** Base URL for API calls, read from FA_API_URL env or default. */
    private static final String API_BASE = System.getenv().getOrDefault(
        "FA_API_URL", "http://localhost:8080/api");

    public static String get(String path) { return call(path, "GET", null); }
    public static String post(String path) { return call(path, "POST", null); }

    static String call(String path, String method, Integer timeoutMs) {
        try {
            int t = timeoutMs != null ? timeoutMs : 180_000;
            var req = HttpRequest.newBuilder()
                .uri(URI.create(API_BASE + path))
                .timeout(Duration.ofMillis(t));
            if ("POST".equals(method)) req = req.POST(HttpRequest.BodyPublishers.noBody());
            else if ("PUT".equals(method)) req = req.PUT(HttpRequest.BodyPublishers.noBody());
            else if ("DELETE".equals(method)) req = req.DELETE();
            else req = req.GET();
            var resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 503) return null;
            if (resp.statusCode() >= 400) {
                String body = resp.body();
                String err = extractError(body);
                System.err.println("错误: HTTP " + resp.statusCode() + (err.isEmpty() ? "" : " — " + err));
                return null;
            }
            return resp.body();
        } catch (java.net.ConnectException e) {
            System.err.println("错误: 无法连接后端 — " + API_BASE.replace("/api",""));
            return null;
        } catch (Exception e) {
            System.err.println("错误: " + e.getMessage());
            return null;
        }
    }

    /** Extract "error" field from a JSON response body. */
    private static String extractError(String body) {
        if (body == null || body.isBlank()) return "";
        try {
            var obj = JsonUtils.parseObject(body);
            var err = obj.getString("error");
            return err != null ? err : "";
        } catch (Exception e) {
            return body.length() > 200 ? body.substring(0, 200) + "..." : body;
        }
    }

    /** Parse a JSON array field into a list of objects. */
    static List<JsonObject> array(String json, String key) {
        var list = new ArrayList<JsonObject>();
        if (json == null || json.isBlank()) return list;
        var arr = JsonUtils.parse(json);
        if (arr == null) return list;
        if (arr instanceof com.jujin.freeway.commons.json.JsonArray a) {
            for (int i = 0; i < a.size(); i++) {
                var o = a.getObject(i);
                if (o != null) list.add(o);
            }
        } else if (arr instanceof JsonObject obj && key != null) {
            var a2 = obj.getArray(key);
            if (a2 != null) {
                for (int i = 0; i < a2.size(); i++) {
                    var o = a2.getObject(i);
                    if (o != null) list.add(o);
                }
            }
        }
        return list;
    }

    // ═══════════════════════════════════════════════════════════════
    // DTO Records & typed API methods
    // ═══════════════════════════════════════════════════════════════

    // ── Quote ───────────────────────────────────────────────────

    public record Quote(String code, String name, String market,
                        double price, double prevClose,
                        double high, double low,
                        double pe, double pb, double peTtm) {}

    public static Quote quote(String code) {
        // 路由修复：美/港股此前恒打 CN 路径（/quote/）→ 404/错数据
        String market = code.matches("^0\\d{4}$") ? "HK"
            : code.matches("^[A-Za-z]{1,5}$") ? "US" : "CN";
        String path = "CN".equals(market)
            ? "/quote/" + code
            : "/" + market.toLowerCase() + "/quote/" + code;
        var json = get(path);
        if (json == null) return null;
        try {
            var o = JsonUtils.parseObject(json);
            if (o == null) return null;
            return new Quote(
                nvl(o.getString("code")), nvl(o.getString("name")),
                nvl(o.getString("market")),
                ndv(o.getDouble("curPrice")), ndv(o.getDouble("lastClose")),
                ndv(o.getDouble("high")), ndv(o.getDouble("low")),
                ndv(o.getDouble("pe")), ndv(o.getDouble("pb")),
                ndv(o.getDouble("peTtm")));
        } catch (Exception e) { return null; }
    }

    // ── Search ─────────────────────────────────────────────────

    public record SearchItem(String code, String name, String market, String type) {}

    public static List<SearchItem> search(String query) {
        var json = get("/search?q=" + encode(query) + "&limit=20");
        if (json == null) return List.of();
        try {
            var root = JsonUtils.parseObject(json);
            var arr = root != null ? root.getArray("results") : null;
            if (arr == null) return List.of();
            var list = new ArrayList<SearchItem>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                var o = arr.getObject(i);
                if (o != null) list.add(new SearchItem(
                    nvl(o.getString("code")), nvl(o.getString("name")),
                    nvl(o.getString("market")), nvl(o.getString("type"))));
            }
            return list;
        } catch (Exception e) { return List.of(); }
    }

    // ── Batch scores ───────────────────────────────────────────

    public record ScoreItem(String code, String name, String industry,
                            double techScore, double fundamentalScore,
                            double sentimentScore, double flowScore,
                            double valueScore, double momentumScore, double garpScore) {}

    public static List<ScoreItem> scores(int topN, String strategy, String date) {
        var q = "?topN=" + topN;
        if (strategy != null) q += "&strategy=" + strategy;
        if (date != null) q += "&date=" + date;
        var json = get("/batch/scores" + q);
        if (json == null) return List.of();
        try {
            var root = JsonUtils.parseObject(json);
            var arr = root != null ? root.getArray("scores") : null;
            if (arr == null) return List.of();
            var list = new ArrayList<ScoreItem>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                var o = arr.getObject(i);
                if (o == null) continue;
                list.add(new ScoreItem(
                    nvl(o.getString("code")), nvl(o.getString("name")), nvl(o.getString("industry")),
                    ndv(o.getDouble("techScore")), ndv(o.getDouble("fundamentalScore")),
                    ndv(o.getDouble("sentimentScore")), ndv(o.getDouble("flowScore")),
                    ndv(o.getDouble("valueScore")), ndv(o.getDouble("momentumScore")),
                    ndv(o.getDouble("garpScore"))));
            }
            return list;
        } catch (Exception e) { return List.of(); }
    }

    // ── Strategy Score (single stock) ────────────────────────────

    public record StrategyScoreResult(String code, String name, String industry,
                                       Map<String, Double> scores,
                                       Object factors,
                                       double roadmapStage) {}

    /** GET /api/strategy/score/{code}?strategy=... — 单只股票多策略评分+因子明细。 */
    public static StrategyScoreResult strategyScore(String code, String strategy) {
        var path = "/strategy/score/" + encode(code);
        if (strategy != null && !strategy.isBlank()) path += "?strategy=" + strategy;
        var json = get(path);
        if (json == null) return null;
        try {
            var obj = JsonUtils.parseObject(json);
            if (obj == null) return null;
            var scoresJson = obj.getObject("scores");
            var scores = new LinkedHashMap<String, Double>();
            if (scoresJson != null) {
                scores.put("aigu", ndv(scoresJson.getDouble("aigu")));
                scores.put("value", ndv(scoresJson.getDouble("value")));
                scores.put("momentum", ndv(scoresJson.getDouble("momentum")));
                scores.put("garp", ndv(scoresJson.getDouble("garp")));
            }
            Object factorsRaw = obj.containsKey("factors") ? obj.get("factors") : Map.of();
            return new StrategyScoreResult(
                nvl(obj.getString("code")), nvl(obj.getString("name")),
                nvl(obj.getString("industry")), scores,
                factorsRaw,
                ndv(obj.getDouble("roadmapStage")));
        } catch (Exception e) {
            System.err.println("解析评分结果失败: " + e.getMessage());
            return null;
        }
    }

    // ── Recommendations ────────────────────────────────────────

    public record RecItem(String code, String name, String industry, String strategy,
                          double score, String signal, String reason, int rank,
                          double techScore, double fundamentalScore) {}

    public static List<RecItem> recommendations() {
        return recommendations("overall");
    }

    /** Get recommendations filtered by source: "overall" or strategy name ("value","momentum","garp"). */
    public static List<RecItem> recommendations(String source) {
        var json = get("/batch/recommendations");
        if (json == null) return List.of();
        try {
            var root = JsonUtils.parseObject(json);
            List<RecItem> list;
            if ("overall".equals(source)) {
                var arr = root != null ? root.getArray("overall") : null;
                if (arr == null) return List.of();
                list = new ArrayList<>(arr.size());
                for (int i = 0; i < arr.size(); i++) {
                    var o = arr.getObject(i);
                    if (o == null) continue;
                    list.add(parseRec(o));
                }
            } else {
                var strategies = root != null ? root.getArray("strategies") : null;
                if (strategies == null) return List.of();
                list = new ArrayList<>();
                for (int i = 0; i < strategies.size(); i++) {
                    var so = strategies.getObject(i);
                    if (so == null) continue;
                    String name = nvl(so.getString("strategy"));
                    if (!source.equals(name)) continue;
                    var picks = so.getArray("picks");
                    if (picks == null) continue;
                    for (int j = 0; j < picks.size(); j++) {
                        var o = picks.getObject(j);
                        if (o != null) list.add(parseRec(o));
                    }
                    break;
                }
            }
            return list;
        } catch (Exception e) { return List.of(); }
    }

    private static RecItem parseRec(com.jujin.freeway.commons.json.JsonObject o) {
        return new RecItem(
            nvl(o.getString("code")), nvl(o.getString("name")),
            nvl(o.getString("industry")), nvl(o.getString("strategy")),
            ndv(o.getDouble("score")), nvl(o.getString("signal")),
            nvl(o.getString("reason")), nvlInt(o.getInt("rank")),
            ndv(o.getDouble("techScore")), ndv(o.getDouble("fundamentalScore")));
    }

    // ── Batch run status ───────────────────────────────────────

    public static String batchRun() {
        var json = post("/batch/run");
        if (json == null) return null;
        try {
            var o = JsonUtils.parseObject(json);
            return o != null ? o.getString("status") : null;
        } catch (Exception e) { return null; }
    }

    public static int batchTotalScored() {
        var json = post("/batch/run");
        if (json == null) return 0;
        try {
            var o = JsonUtils.parseObject(json);
            return o != null ? (int) ndv(o.getDouble("totalScored")) : 0;
        } catch (Exception e) { return 0; }
    }


    // ── Sector ─────────────────────────────────────────────────

    public record SectorItem(String date, String name, double changePct, double score) {}



    private static List<SectorItem> parseSectorList(String json, String key) {
        try {
            var root = JsonUtils.parseObject(json);
            var arr = root != null ? root.getArray(key) : null;
            if (arr == null) return List.of();
            var list = new ArrayList<SectorItem>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                var o = arr.getObject(i);
                if (o == null) continue;
                list.add(new SectorItem(
                    nvl(o.getString("date")), nvl(o.getString("name")),
                    ndv(o.getDouble("changePct")), ndv(o.getDouble("score"))));
            }
            return list;
        } catch (Exception e) { return List.of(); }
    }

    // ── Sentiment ──────────────────────────────────────────────

    public record SentimentResult(double overall, int count, String signal) {}

    public static SentimentResult sentiment(String market) {
        var json = get("/sentiment/" + market);
        if (json == null) return null;
        try {
            var o = JsonUtils.parseObject(json);
            if (o == null) return null;
            return new SentimentResult(
                ndv(o.getDouble("overall")), nvlInt(o.getInt("count")),
                nvl(o.getString("signal")));
        } catch (Exception e) { return null; }
    }

    // ── Backtest ───────────────────────────────────────────────

    public record BacktestMetrics(double totalReturn, double annualizedReturn,
                                   double benchmarkReturn, double sharpe,
                                   double maxDrawdown, double winRate) {}


    // ── Memory/Reflection ──────────────────────────────────────

    public record MemoryItem(String code, String investStyle, String decision,
                              int confidence, String date, boolean pending,
                              String rawReturn, String reflection) {}

    public static List<MemoryItem> memoryList() {
        var json = get("/memory");
        if (json == null) return List.of();
        try {
            // 后端返回 {count, entries:[...]}，条目字段为 ticker（契约错位修复：
            // 旧实现按根数组 + code 解析 → 恒空）
            var o = JsonUtils.parseObject(json);
            if (o == null) return List.of();
            var arr = o.getArray("entries");
            if (arr == null) arr = JsonUtils.parseArray(json);
            var list = new ArrayList<MemoryItem>(arr != null ? arr.size() : 0);
            if (arr == null) return list;
            for (int i = 0; i < arr.size(); i++) {
                var it = arr.getObject(i);
                if (it == null) continue;
                list.add(new MemoryItem(
                    firstNonBlank(it.getString("ticker"), it.getString("code")),
                    nvl(it.getString("investStyle")),
                    nvl(it.getString("decision")), nvlInt(it.getInt("confidence")),
                    nvl(it.getString("date")), it.getBoolean("pending") != null && it.getBoolean("pending"),
                    nvl(it.getString("rawReturn")), nvl(it.getString("reflection"))));
            }
            return list;
        } catch (Exception e) { return List.of(); }
    }

    // ── DataFeed status ────────────────────────────────────────

    public record DataFeedStatus(String topic, int adapters, String bestSource) {}

    public static List<DataFeedStatus> dataFeedHealth() {
        var json = get("/datafeed?detail=adapters");
        if (json == null) return List.of();
        try {
            var o = JsonUtils.parseObject(json);
            var arr = o != null ? o.getArray("adapters") : null;
            if (arr == null) return List.of();
            var list = new ArrayList<DataFeedStatus>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                var a = arr.getObject(i);
                if (a == null) continue;
                list.add(new DataFeedStatus(
                    nvl(a.getString("topic")), nvlInt(a.getInt("adapterCount")),
                    nvl(a.getString("bestSource"))));
            }
            return list;
        } catch (Exception e) { return List.of(); }
    }

    // ── Scheduler ─────────────────────────────────────────────

    public record SchedulerTask(String id, String cron, String nextRun,
                                 String lastRan, long lastDurationMs, boolean lastOk) {}

    public record SchedulerStatus(boolean running, List<SchedulerTask> tasks) {}

    public static SchedulerStatus scheduler() {
        var json = get("/scheduler");
        if (json == null) return new SchedulerStatus(false, List.of());
        try {
            var root = JsonUtils.parseObject(json);
            boolean running = root.getBoolean("running") != null && root.getBoolean("running");
            var arr = root.getArray("tasks");
            var tasks = new ArrayList<SchedulerTask>();
            if (arr != null) {
                for (int i = 0; i < arr.size(); i++) {
                    var o = arr.getObject(i);
                    if (o == null) continue;
                    tasks.add(new SchedulerTask(
                        nvl(o.getString("id")), nvl(o.getString("cron")),
                        nvl(o.getString("nextRun")), nvl(o.getString("lastRan")),
                        o.getLong("lastDurationMs") != null ? o.getLong("lastDurationMs") : 0,
                        o.getBoolean("lastOk") != null && o.getBoolean("lastOk")));
                }
            }
            return new SchedulerStatus(running, tasks);
        } catch (Exception e) { return new SchedulerStatus(false, List.of()); }
    }

    // ── Diagnosis ────────────────────────────────────────────

    public record DiagAnalyst(String role, String summary, String sentiment, int confidence) {}
    public record DiagResult(String code, String name, String date, String decision,
                              int confidence, int position, String reasoning,
                              List<DiagAnalyst> analysts, String debateSummary,
                              String investmentPlan, String tradingPlan,
                              String riskDebateSummary) {}

    /** Full LLM diagnosis (can take 2-5 min). Returns null on timeout/no-LLM. */
    public static DiagResult diagnose(String code, String mode) {
        var path = "/analysis/" + code;
        if (mode != null) path += "?mode=" + mode;
        var json = call(path, "GET", 600_000);
        return parseDiagResult(json);
    }

    /** Cached latest diagnosis result. Fast, no LLM call. */
    public static DiagResult diagnoseLatest(String code) {
        var json = get("/analysis/" + code + "/latest");
        return parseDiagResult(json);
    }

    /** Full report with trend data. */
    public static DiagResult diagnoseReport(String code) {
        var json = get("/analysis/" + code + "/report");
        return parseDiagResult(json);
    }

    /**
     * 解析诊断结果 — 兼容两种后端形态（契约错位修复）：
     * <ol>
     *   <li>同步端点 /api/analysis/{code}：record 形态 — ticker/tickerName + analystReports 数组</li>
     *   <li>缓存/最新端点 /api/analysis/{code}/latest：map 形态 — code/name + analystReports JSON 字符串</li>
     * </ol>
     */
    private static DiagResult parseDiagResult(String json) {
        try {
            var o = JsonUtils.parseObject(json);
            if (o == null) return null;
            // Parse analyst reports — 数组或 JSON 字符串
            var analysts = new ArrayList<DiagAnalyst>();
            Object reportsObj = o.get("analystReports");
            if (reportsObj instanceof com.jujin.freeway.commons.json.JsonArray arr) {
                for (int i = 0; i < arr.size(); i++) {
                    var ro = arr.getObject(i);
                    if (ro != null) analysts.add(new DiagAnalyst(
                        nvl(ro.getString("role")), nvl(ro.getString("summary")),
                        nvl(ro.getString("sentiment")), nvlInt(ro.getInt("confidence"))));
                }
            } else if (reportsObj instanceof String s && !s.isBlank()) {
                try {
                    var arr = JsonUtils.parse(s);
                    if (arr instanceof com.jujin.freeway.commons.json.JsonArray a) {
                        for (int i = 0; i < a.size(); i++) {
                            var ro = a.getObject(i);
                            if (ro != null) analysts.add(new DiagAnalyst(
                                nvl(ro.getString("role")), nvl(ro.getString("summary")),
                                nvl(ro.getString("sentiment")), nvlInt(ro.getInt("confidence"))));
                        }
                    }
                } catch (Exception ignored) {}
            }
            // record 形态: ticker/tickerName；map 形态: code/name
            String code = firstNonBlank(o.getString("ticker"), o.getString("code"));
            String name = firstNonBlank(o.getString("tickerName"), o.getString("name"));
            return new DiagResult(
                code, name, nvl(o.getString("date")),
                nvl(o.getString("decision")), nvlInt(o.getInt("confidence")),
                nvlInt(o.getInt("position")), nvl(o.getString("reasoning")),
                analysts,
                nvl(o.getString("debateSummary")), nvl(o.getString("investmentPlan")),
                nvl(o.getString("tradingPlan")), nvl(o.getString("riskDebateSummary")));
        } catch (Exception e) { return null; }
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b != null ? b : "");
    }

    // ── K-line ───────────────────────────────────────────────

    public record KLineBar(String date, double open, double high, double low,
                            double close, long volume, double amount) {}

    public static List<KLineBar> kline(String code, String market) {
        return kline(code, market, 200);
    }

    public static List<KLineBar> kline(String code, String market, int bars) {
        // 后端路由：/api/us/kline/{ticker}、/api/hk/kline/{code}（契约错位修复：
        // 旧代码拼 /us/quote/{code}/kline 对美/港股恒 404）
        var prefix = "CN".equals(market) ? "" : "/" + market.toLowerCase();
        var json = get(prefix + "/kline/" + code + "?bars=" + bars);
        if (json == null) return List.of();
        var list = new ArrayList<KLineBar>();
        for (var o : array(json, null)) list.add(new KLineBar(
            nvl(o.getString("date")), ndv(o.getDouble("open")), ndv(o.getDouble("high")),
            ndv(o.getDouble("low")), ndv(o.getDouble("close")),
            (long)ndv(o.getDouble("volume")), ndv(o.getDouble("amount"))));
        return list;
    }

    // ── Indicator ─────────────────────────────────────────────

    public record IndicatorResult(String name, List<String> labels, List<Double> values) {}

    public static IndicatorResult indicator(String code, String name, String market) {
        var prefix = "CN".equals(market) ? "/cn" : "/" + market.toLowerCase();
        var json = get(prefix + "/indicator/" + code + "/" + name);
        if (json == null) return null;
        try {
            var o = JsonUtils.parseObject(json);
            var labels = new ArrayList<String>(); var vals = new ArrayList<Double>();
            var la = o.getArray("labels"); if (la != null) for (int i=0;i<la.size();i++) labels.add(la.getString(i));
            var va = o.getArray("values"); if (va != null) for (int i=0;i<va.size();i++) vals.add(ndv(va.getDouble(i)));
            return new IndicatorResult(nvl(o.getString("name")), labels, vals);
        } catch (Exception e) { return null; }
    }

    // ── Portfolio ─────────────────────────────────────────────

    public record PortfolioHolding(String code, String name, double shares, double avgCost,
                                     double price, double returnPct, double weight) {}

    public static List<PortfolioHolding> portfolio() {
        var json = get("/portfolio");
        if (json == null) return List.of();
        var list = new ArrayList<PortfolioHolding>();
        var holdings = array(json, "holdings");
        for (var o : holdings) list.add(new PortfolioHolding(
            nvl(o.getString("code")), nvl(o.getString("name")),
            ndv(o.getDouble("shares")), ndv(o.getDouble("avgCost")),
            ndv(o.getDouble("price")), ndv(o.getDouble("returnPct")),
            ndv(o.getDouble("weight"))));
        return list;
    }

    // ── Watchlist overview ────────────────────────────────────

    public record OverviewStock(String code, String name, double price, double changePct,
                                  double pe, String decision, int confidence) {}

    public static List<OverviewStock> overview(String market) {
        var json = get("/watchlist/overview/" + market);
        if (json == null) return List.of();
        var list = new ArrayList<OverviewStock>();
        for (var o : array(json, "stocks")) list.add(new OverviewStock(
            nvl(o.getString("code")), nvl(o.getString("name")),
            ndv(o.getDouble("price")), ndv(o.getDouble("changePct")),
            ndv(o.getDouble("pe")), nvl(o.getString("decision")),
            nvlInt(o.getInt("confidence"))));
        return list;
    }

    // ── Screen ────────────────────────────────────────────────

    public record ScreenSignal(String code, String name, String signal, double score, String reason) {}

    public static List<ScreenSignal> screen() {
        var json = get("/screen");
        if (json == null) return List.of();
        var list = new ArrayList<ScreenSignal>();
        for (var o : array(json, null)) list.add(new ScreenSignal(
            nvl(o.getString("code")), nvl(o.getString("name")),
            nvl(o.getString("signal")), ndv(o.getDouble("score")),
            nvl(o.getString("reason"))));
        return list;
    }

    // ── Pulse ─────────────────────────────────────────────────

    public static String pulse(String code) {
        var json = get("/pulse/" + code);
        return json;
    }

    // ── DAG ───────────────────────────────────────────────────

    public static String dag() { return get("/dag"); }

    // ── DataFeed ──────────────────────────────────────────────


    // ── Status ────────────────────────────────────────────────

    public static String status() { return call("/analysis/health", "GET", 5000); }

    // ── Metrics ───────────────────────────────────────────────

    public record SysMetrics(long diagnosisTotal, long diagnosisSuccess, long diagnosisFailed,
                              long tokensUsed, String estimatedCost) {}

    public static SysMetrics metrics() {
        var json = get("/metrics");
        if (json == null) return null;
        try {
            // 后端结构 {diagnosis:{total,success,failed,...}, llm:{tokensUsed,estimatedCost}, ...}
            // （契约错位修复：旧解析 analysis_count/debate_rounds 等键不存在 → 恒 0）
            var o = JsonUtils.parseObject(json);
            var diag = o != null ? o.getObject("diagnosis") : null;
            var llm = o != null ? o.getObject("llm") : null;
            return new SysMetrics(
                diag != null && diag.get("total") != null ? ((Number) diag.get("total")).longValue() : 0,
                diag != null && diag.get("success") != null ? ((Number) diag.get("success")).longValue() : 0,
                diag != null && diag.get("failed") != null ? ((Number) diag.get("failed")).longValue() : 0,
                llm != null && llm.get("tokensUsed") != null ? ((Number) llm.get("tokensUsed")).longValue() : 0,
                llm != null ? String.valueOf(llm.get("estimatedCost")) : "");
        } catch (Exception e) { return null; }
    }

    // ── Memory ────────────────────────────────────────────────

    public static List<MemoryItem> memoryGet(String code) {
        var json = code != null ? get("/memory/" + code) : get("/memory");
        if (json == null) return List.of();
        if (code != null) {
            try {
                var o = JsonUtils.parseObject(json);
                return o != null ? List.of(new MemoryItem(
                    nvl(o.getString("code")), nvl(o.getString("investStyle")),
                    nvl(o.getString("decision")), nvlInt(o.getInt("confidence")),
                    nvl(o.getString("date")), o.getBoolean("pending") != null && o.getBoolean("pending"),
                    nvl(o.getString("rawReturn")), nvl(o.getString("reflection")))) : List.of();
            } catch (Exception e) { return List.of(); }
        }
        return memoryList();
    }



    // ── History ───────────────────────────────────────────────

    public record HistoryEntry(String code, String date, String decision,
                                int confidence, double rawReturn) {}

    public static List<HistoryEntry> history(String code, int limit) {
        var path = code != null ? "/analysis/" + code + "/history?limit=" + limit
            : "/analysis/history?limit=" + limit;
        var json = get(path);
        if (json == null) return List.of();
        var list = new ArrayList<HistoryEntry>();
        var key = code != null ? "entries" : "results";
        for (var o : array(json, key)) list.add(new HistoryEntry(
            nvl(o.getString("code")), nvl(o.getString("date")),
            nvl(o.getString("decision")), nvlInt(o.getInt("confidence")),
            ndv(o.getDouble("rawReturn"))));
        return list;
    }

    public static DiagResult rerun(String code) {
        var json = post("/analysis/" + code + "/rerun");
        return parseDiagResult(json);
    }

    // ── Trend ─────────────────────────────────────────────────

    public static String trend(String code) { return get("/analysis/" + code + "/trend"); }

    // ── Health-all ────────────────────────────────────────────


    // ── Stats ─────────────────────────────────────────────────


    // ── Recent ────────────────────────────────────────────────

    public static List<HistoryEntry> recent(int limit) {
        return history(null, limit);
    }

    // ── Data stats ────────────────────────────────────────────

    public record DataStats(String code, int bars, String storePath) {}


    // ── Data freshness ────────────────────────────────────────


    // ── Collect ───────────────────────────────────────────────


    // ── Profile ───────────────────────────────────────────────


    // ── Backtest latest ───────────────────────────────────────


    // ── Health ─────────────────────────────────────────────────

    public static boolean health() {
        try {
            var req = HttpRequest.newBuilder()
                .uri(URI.create(API_BASE.replace("/api", "/healthz")))
                .timeout(Duration.ofSeconds(5))
                .GET().build();
            var resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200;
        } catch (Exception e) { return false; }
    }

    // ── Internal ───────────────────────────────────────────────

    private static String encode(String s) {
        try { return java.net.URLEncoder.encode(s, "UTF-8"); }
        catch (Exception e) { return s; }
    }

    static String nvl(String s) { return s != null ? s : ""; }
    static double ndv(Double d) { return d != null ? d : 0; }
    static int nvlInt(Integer i) { return i != null ? i : 0; }
}
