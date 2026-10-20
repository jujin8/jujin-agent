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
 *
 * <p>复用 {@link Fa} 的共享 HttpClient 与可配置 base URL（{@code FA_API_URL} 或 {@code -u/--url}），
 * 避免双连接池与双 base 解析漂移。
 */
public final class ApiClient {

    private ApiClient() {}

    // ── HTTP helpers ──────────────────────────────────────────────

    static String get(String path) { return call(path, "GET", null); }
    static String post(String path) { return call(path, "POST", null); }

    static String call(String path, String method, Integer timeoutMs) {
        try {
            int t = timeoutMs != null ? timeoutMs : 180_000;
            var req = HttpRequest.newBuilder()
                .uri(URI.create(Fa.apiBase + path))
                .timeout(Duration.ofMillis(t));
            if ("POST".equals(method)) req = req.POST(HttpRequest.BodyPublishers.noBody());
            else if ("PUT".equals(method)) req = req.PUT(HttpRequest.BodyPublishers.noBody());
            else if ("DELETE".equals(method)) req = req.DELETE();
            else req = req.GET();
            var resp = Fa.HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 503) return null;
            if (resp.statusCode() >= 400) {
                String body = resp.body();
                String err = extractError(body);
                System.err.println("错误: HTTP " + resp.statusCode() + (err.isEmpty() ? "" : " — " + err));
                return null;
            }
            return resp.body();
        } catch (java.net.ConnectException e) {
            System.err.println("错误: 无法连接后端 — " + Fa.apiBase.replace("/api",""));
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
                            double valueScore, double momentumScore, double garpScore,
                            double aiguScore, boolean aiguPattern, String aiguFail) {}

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
                // 艾古形态判定（买入条件合入选股）：aiguPattern/aiguFail 由
                // /api/batch/scores 随每条评分给出——分数排名 ≠ 实际可买。
                var failArr = o.getArray("aiguFail");
                StringBuilder fail = new StringBuilder();
                if (failArr != null) {
                    for (int k = 0; k < failArr.size(); k++) {
                        if (k > 0) fail.append('/');
                        fail.append(failArr.getString(k));
                    }
                }
                list.add(new ScoreItem(
                    nvl(o.getString("code")), nvl(o.getString("name")), nvl(o.getString("industry")),
                    ndv(o.getDouble("techScore")), ndv(o.getDouble("fundamentalScore")),
                    ndv(o.getDouble("sentimentScore")), ndv(o.getDouble("flowScore")),
                    ndv(o.getDouble("valueScore")), ndv(o.getDouble("momentumScore")),
                    ndv(o.getDouble("garpScore")), ndv(o.getDouble("aiguScore")),
                    Boolean.TRUE.equals(o.getBoolean("aiguPattern")), fail.toString()));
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
        // 读计数用 GET /api/batch/status —— 旧实现 POST /batch/run 会再跑一次
        // 全市场评分（数分钟 LLM/算力）只为拿一个数字。
        String body = get("/batch/status");
        if (body == null) return -1;
        try { return Integer.parseInt(Fa.attr(body, "totalScored")); }
        catch (NumberFormatException e) { return -1; }
    }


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
                              String riskDebateSummary,
                              String risk, String exitPlan, String stockholdersPlan) {}

    /** Full LLM diagnosis (can take 2-5 min). Returns null on timeout/no-LLM. */
    public static DiagResult diagnose(String code, String mode) {
        var path = "/analysis/" + code;
        if (mode != null) path += "?mode=" + mode;
        var json = call(path, "GET", 600_000);
        return parseDiagResult(json);
    }

    /** SSE 流式诊断事件（经解析）。 */
    public record DiagSseEvent(String node, String status, String label,
                               int progress, String sentiment, String message, DiagResult result) {}

    /**
     * 流式诊断结果与恢复语义：
     * <ul>
     *   <li>{@code result != null} — 成功</li>
     *   <li>{@code lastError != null} — 关键节点失败（服务端不入库，轮询无意义）</li>
     *   <li>两者皆空 — 连接中断，服务端会继续跑完并落盘 → 调用方应轮询
     *       {@link #awaitLatestDiagnosis} 而非重跑</li>
     * </ul>
     */
    public record DiagStreamOutcome(DiagResult result, String lastError,
                                    long firstEventNanos, long lastEventNanos, int eventCount) {
        /** 全部数据事件在极短时间内到达且节点数足够多 → 当日缓存回放 */
        public boolean likelyCacheReplay() {
            return result != null && eventCount > 10
                && (lastEventNanos - firstEventNanos) < 2_500_000_000L;
        }
    }

    /**
     * 流式诊断：消费 /analysis/{code}/stream 的 SSE 事件并逐个回调。
     * 全程有服务端 15s 心跳保活。
     */
    public static DiagStreamOutcome diagnoseStream(String code, String mode,
                                                   java.util.function.Consumer<DiagSseEvent> onEvent) {
        String path = "/analysis/" + code + "/stream";
        if (mode != null) path += "?mode=" + mode;
        try {
            var req = HttpRequest.newBuilder()
                .version(HttpClient.Version.HTTP_1_1) // SSE 流禁用 h2c 升级——引擎升级后分帧语义变化导致客户端读不到事件
                .uri(URI.create(Fa.apiBase + path))
                .timeout(Duration.ofMinutes(60))
                .header("Accept", "text/event-stream")
                .GET().build();
            var resp = Fa.HTTP.send(req, HttpResponse.BodyHandlers.ofLines());
            if (resp.statusCode() != 200) {
                String hint = resp.statusCode() == 503
                    ? "LLM 未配置或服务不可用（设置 LLM_API_KEY 后重启后端）"
                    : "HTTP " + resp.statusCode();
                return new DiagStreamOutcome(null, hint, 0, 0, 0);
            }
            final DiagResult[] out = new DiagResult[1];
            final String[] lastError = new String[1];
            final long[] first = {0}, last = {0};
            final int[] count = {0};
            resp.body().forEach(line -> {
                String l = line.strip();
                if (!l.startsWith("data:")) return; // 忽略 ": ping" 心跳与空行
                DiagSseEvent ev = parseSseDiag(l.substring(5).strip());
                if (ev == null) return;
                if (count[0]++ == 0) first[0] = System.nanoTime();
                last[0] = System.nanoTime();
                if ("result".equals(ev.status()) && ev.result() != null) out[0] = ev.result();
                else {
                    if ("error".equals(ev.status()))
                        lastError[0] = ev.label() + "：" + ev.message();
                    if (onEvent != null) onEvent.accept(ev);
                }
            });
            return new DiagStreamOutcome(out[0], lastError[0], first[0], last[0], count[0]);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new DiagStreamOutcome(null, null, 0, 0, 0);
        } catch (Exception e) {
            return new DiagStreamOutcome(null, null, 0, 0, 0); // 连接级中断 → dropped 语义
        }
    }

    /** 打开全局 SSE 事件流 /events/stream（长连接）。失败返回 null（调用方回退轮询）。 */
    static java.io.InputStream openEventsStream() {
        try {
            var req = HttpRequest.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .uri(URI.create(Fa.apiBase + "/events/stream"))
                .timeout(Duration.ofMillis(600_000)).GET().build();
            var resp = Fa.HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
            return resp.statusCode() == 200 ? resp.body() : null;
        } catch (Exception e) { return null; }
    }

    /** 轮询当日最新诊断直至出现（断连后服务端仍会完成落盘）。超时返回 null。 */
    public static DiagResult awaitLatestDiagnosis(String code, int seconds) {
        long deadline = System.currentTimeMillis() + seconds * 1000L;
        String today = java.time.LocalDate.now().toString();
        while (System.currentTimeMillis() < deadline) {
            var r = diagnoseLatest(code);
            if (r != null && today.equals(r.date())
                    && r.decision() != null && !r.decision().isBlank()) return r;
            try { Thread.sleep(15_000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
        }
        return null;
    }

    private static DiagSseEvent parseSseDiag(String json) {
        try {
            var o = JsonUtils.parseObject(json);
            if (o == null) return null;
            String status = nvl(o.getString("status"));
            if (o.get("extra") instanceof JsonObject ex && "result".equals(status)) {
                return new DiagSseEvent("", status, "", 100, "", "",
                    diagResultFromExtra(ex));
            }
            Object prog = o.get("progress");
            int progress = 0;
            if (prog instanceof Number n) progress = n.intValue();
            else if (prog != null) { try { progress = Integer.parseInt(prog.toString()); } catch (NumberFormatException ignored) {} }
            var extra = o.get("extra") instanceof JsonObject ex2 ? ex2 : null;
            return new DiagSseEvent(nvl(o.getString("node")), status,
                nvl(o.getString("label")), progress,
                extra != null ? nvl(extra.getString("sentiment")) : "",
                extra != null ? nvl(extra.getString("summary")) : nvl(o.getString("message")),
                null);
        } catch (Exception e) { return null; }
    }

    /** 从 SSE result 事件的 extra 键组装 DiagResult（键与 DiagnosisEvent.result 对齐）。 */
    private static DiagResult diagResultFromExtra(JsonObject ex) {
        var analysts = new ArrayList<DiagAnalyst>();
        String arJson = nvl(ex.getString("analystReportsJson"));
        if (!arJson.isBlank()) {
            try {
                var arr = JsonUtils.parse(arJson);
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
        return new DiagResult(
            nvl(ex.getString("ticker")), nvl(ex.getString("tickerName")),
            nvl(ex.getString("date")), nvl(ex.getString("decision")),
            nvlInt(ex.getInt("confidence")), nvlInt(ex.getInt("position")),
            nvl(ex.getString("reasoning")), analysts,
            nvl(ex.getString("debateSummary")), nvl(ex.getString("investmentPlan")),
            nvl(ex.getString("tradingPlan")), nvl(ex.getString("riskDebateSummary")),
            nvl(ex.getString("risk")), nvl(ex.getString("exitPlan")),
            nvl(ex.getString("stockholdersPlan")));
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
                nvl(o.getString("tradingPlan")), nvl(o.getString("riskDebateSummary")),
                nvl(o.getString("risk")), nvl(o.getString("exitPlan")),
                nvl(o.getString("stockholdersPlan")));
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

    // ── K-line ───────────────────────────────────────────────

    public record OverviewStock(String code, String name, double price, double changePct,
                                  double pe, String decision, int confidence) {}

    public static List<OverviewStock> overview(String market) {
        var json = get("/watchlist/overview/" + market);
        if (json == null) return List.of();
        var list = new ArrayList<OverviewStock>();
        for (var o : array(json, "stocks")) list.add(new OverviewStock(
            nvl(o.getString("code")), nvl(o.getString("name")),
            ndv(o.getDouble("price")), ndv(o.getDouble("changePct")),
            ndv(o.getDouble("pe")), nvl(o.getString("lastDecision")),
            0));
        return list;
    }

    // ── Watchlist overview ────────────────────────────────────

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
                    firstNonBlank(o.getString("ticker"), o.getString("code")), nvl(o.getString("investStyle")),
                    nvl(o.getString("decision")), nvlInt(o.getInt("confidence")),
                    nvl(o.getString("date")), o.getBoolean("pending") != null && o.getBoolean("pending"),
                    nvl(o.getString("rawReturn")), nvl(o.getString("reflection")))) : List.of();
            } catch (Exception e) { return List.of(); }
        }
        return memoryList();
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
