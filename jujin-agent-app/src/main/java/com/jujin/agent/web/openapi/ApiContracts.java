package com.jujin.agent.web.openapi;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.jujin.agent.web.openapi.Schemas.*;

/**
 * 路由 → schema 的**唯一契约清单**（代码即契约，不手写第二份 OpenAPI）。
 *
 * <p>覆盖策略：长任务/状态/回测/重放/账本等形状稳定的域完整建模；其余路由由
 * {@link OpenApiDocument} 自动补成通用 JSON 对象并打 {@code x-unmodeled} 标记。
 * 未建模不是错误，但覆盖率有棘轮测试（只能升不能降）。
 *
 * <p>schema 默认是**开放对象**（不写 additionalProperties=false）：handler 多返回一个
 * 字段不会让契约失效；这与"契约用来防止删字段/改类型"的目标一致。
 */
public final class ApiContracts {

    private static final Map<String, ApiOperation> OPERATIONS = new LinkedHashMap<>();
    private static final Map<String, Schema> COMPONENTS = new LinkedHashMap<>();

    static {
        defineComponents();
        defineRunsAndReplay();
        defineQuantAndStatus();
        defineChatAndSessions();
        defineLedgerAndDiagnosis();
        defineMarketAndAccount();
    }

    private ApiContracts() {}

    public static Optional<ApiOperation> find(String method, String path) {
        return Optional.ofNullable(OPERATIONS.get(key(method, path)));
    }

    /** 已显式建模的全部操作（测试用：检查没有指向不存在路由的陈条）。 */
    public static List<ApiOperation> modeled() {
        return OPERATIONS.values().stream().filter(ApiOperation::modeled).toList();
    }

    /** components 里登记的全部 schema（按名字排序由渲染器负责）。 */
    public static Map<String, Schema> components() {
        return Map.copyOf(COMPONENTS);
    }

    // ── 组件 ────────────────────────────────────────────────

    private static void defineComponents() {
        component("ErrorBody", obj("统一错误体（框架 ErrorMapper 输出）",
            req("error", str()), req("code", str()),
            opt("details", freeform("结构化细节（校验字段、405 Allow 等）"))));
        component("SimpleStatus", obj(req("status", str())));

        component("RunView", obj(
            req("runId", str()), req("kind", str()), req("title", str()),
            req("status", str()), req("terminal", bool()), req("executed", bool()),
            opt("currentStep", nullable(str())), req("stepsDone", integer()),
            req("elapsedMs", integer()), opt("summary", nullable(str())),
            opt("error", nullable(str()))));
        component("RunCancel", obj(
            req("runId", str()), req("status", str()), req("cancelled", bool()),
            req("message", str())));

        component("ReplaySubmit", obj(
            req("runId", str()), req("kind", str()), req("status", str()),
            req("market", str()), req("from", date()), req("to", date()),
            req("stocks", integer()), req("estimatedDiagnoses", integer()),
            req("estimatedLlmCalls", integer()), req("budgetDiagnoses", integer()),
            req("statusUrl", str()), req("resultUrl", str()), req("cancelUrl", str()),
            req("note", str())));
        component("ReplayDay", obj(
            req("date", date()), req("decision", str()), req("confidence", integer()),
            req("position", integer()), opt("entryPrice", number()),
            opt("exitPrice", number()), opt("returnPct", number()), req("win", bool())));
        component("StockReplay", obj(
            req("code", str()), req("totalRuns", integer()), req("wins", integer()),
            req("losses", integer()), req("winRate", number()), req("avgReturn", number()),
            req("avgWinReturn", number()), req("avgLossReturn", number()),
            req("results", arr(ref("ReplayDay")))));
        component("ReplayResult", obj(
            req("runId", str()), req("market", str()), req("from", date()), req("to", date()),
            req("stocks", arr(ref("StockReplay"))), req("totalRuns", integer()),
            req("wins", integer()), req("losses", integer()), req("winRate", number()),
            req("avgReturn", number()), req("elapsedMs", integer())));
        component("ReplayRun", obj(
            req("runId", str()), req("kind", str()), req("title", str()),
            req("status", str()), req("terminal", bool()),
            opt("currentStep", nullable(str())), req("stepsDone", integer()),
            req("elapsedMs", integer()), opt("summary", nullable(str())),
            opt("error", nullable(str())), req("resultAvailable", bool()),
            opt("result", ref("ReplayResult"))));
        component("ReplayCsv", obj(req("csv", str()), req("count", integer())));

        component("QuantBacktestSubmit", obj(
            req("status", str()), req("strategy", str()), req("runId", str()),
            req("totalDays", integer())));
        component("QuantBacktestCancel", obj(
            req("runId", str()), req("cancelled", bool()), req("state", str()),
            req("message", str())));
        component("QuantBacktestProgress", obj(
            req("running", bool()), opt("state", str()), opt("strategyId", str()),
            opt("currentDay", integer()), opt("totalDays", integer()),
            opt("date", str()), opt("error", str())));
        component("ObjectList", obj(req("results", arr(freeform("列表项")))));

        component("BatchStatus", obj(
            req("date", date()), req("status", str()), req("totalScored", integer()),
            req("topCount", integer()), req("topScores", arr(freeform("StockScore"))),
            req("running", bool())));
        component("PrecomputeStatus", obj(
            req("earliestDate", str()), req("latestDate", str()),
            req("tradingDays", integer()), req("totalFactorRows", integer()),
            req("running", bool()), req("phase", str()), req("totalStocks", integer()),
            req("doneStocks", integer()), req("progressPct", integer())));
        component("BackfillStatus", obj(
            req("status", str()), opt("startedAt", nullable(str())),
            opt("completedAt", nullable(str())), req("phases", freeform("各阶段进度")),
            req("running", bool())));

        component("ChatRequest", obj(
            req("message", str()), opt("sessionId", str()), opt("hitl", bool())));
        component("ChatReply", obj(
            req("type", str()), req("sessionId", str()), req("turnId", str()),
            req("text", str()), req("awaitingUser", bool()), req("aborted", bool()),
            req("stop", str()), req("incomplete", bool()),
            req("citations", arr(freeform("引用")))));
        component("ChatAccepted", obj(
            req("accepted", bool()), req("sessionId", str()), req("queued", bool()),
            req("retryable", bool()), opt("queuePosition", str()),
            req("eventsPath", str())));
        component("ChatBusy", obj(
            req("error", str()), req("reason", str()), req("retryable", bool())));
        component("ChatRejected", obj(
            req("accepted", bool()), req("reason", str()), req("sessionId", str()),
            req("retryable", bool())));

        component("SessionItem", obj(
            req("id", str()), req("updatedAt", dateTime()), req("eventCount", integer()),
            req("turnState", str()), req("exists", bool()), req("visible", bool()),
            req("live", bool()), req("idleMs", integer()), req("awaitingMs", integer()),
            req("stalled", bool()), req("queued", integer()), req("queuePaused", bool())));
        component("SessionList", obj(req("sessions", arr(ref("SessionItem")))));
        component("SessionStatus", obj(
            req("sessionId", str()), req("lastSeq", integer()), req("turnState", str()),
            req("live", bool()), req("running", bool()), req("awaitingApproval", bool()),
            req("approvalId", str()), req("awaitingQuestion", bool()),
            req("questionCount", integer()), req("queued", integer()),
            req("inflight", integer()), req("steerPending", integer()),
            req("queuePaused", bool()), req("queueFull", bool()), req("occupied", bool()),
            req("canAccept", bool()), req("admission", str())));
        component("ApprovalPending", obj(
            req("sessionId", str()), req("pending", bool()),
            opt("approval", freeform("待审批批次"))));
        component("QuestionList", obj(
            req("sessionId", str()), req("questions", arr(freeform("问题")))));

        component("LedgerStats", obj(
            req("totalRows", integer()), req("excludedRows", integer()),
            req("qualityCounts", freeform("质量计数")), req("unknownConfidenceRows", integer()),
            req("directionalTotal", integer()),
            req("byStrategy", arr(freeform("策略桶"))),
            req("byHorizon", arr(freeform("周期桶"))),
            req("calibration", arr(freeform("置信度校准"))),
            req("notes", arr(str())), req("account", str()), req("source", str())));
        component("LedgerPending", obj(
            req("account", str()), req("today", date()), req("count", integer()),
            req("pending", arr(freeform("到期决策")))));
        component("LedgerRoles", obj(
            req("account", str()), req("slice", str()),
            req("roles", arr(freeform("角色命中率"))), req("notes", arr(str()))));

        component("DiagnosisView", obj(
            req("ticker", str()), req("tickerName", str()), req("date", str()),
            req("decision", str()), req("confidence", number()),
            req("calibratedConfidence", number()), req("calibrationApplied", bool()),
            req("calibrationSamples", integer()), req("reasoning", str()),
            req("analystReports", arr(freeform("分析师报告"))),
            req("debateSummary", str()), req("investmentPlan", str()),
            req("tradingPlan", str()), req("riskDebateSummary", str()),
            req("position", number()), req("risk", str()), req("exitPlan", str()),
            req("stockholdersPlan", str()), opt("stockInfo", freeform("股票元数据")),
            req("invalidation", str()), req("degraded", bool()),
            req("degradedReason", str())));
        component("DiagnosisTrend", obj(
            req("code", str()), req("decision", str()), req("confidence", number()),
            req("calibratedConfidence", number()), req("calibrationApplied", bool()),
            req("calibrationSamples", integer()), req("position", number()),
            req("trend", str()), req("hasPrevious", bool())));
        component("DiagnosisHistory", obj(
            req("code", str()), req("style", str()), req("total", integer()),
            req("history", arr(freeform("历史诊断")))));
        component("RerunResult", obj(
            req("rerun", str()), req("decision", str()), req("confidence", number()),
            req("calibratedConfidence", number()), req("calibrationApplied", bool()),
            req("calibrationSamples", integer()), req("position", number())));

        component("MarketQuote", obj(
            req("code", str()), req("name", str()), req("market", str()),
            opt("curPrice", number()), opt("lastClose", number()), opt("open", number()),
            opt("high", number()), opt("low", number()), opt("volume", number()),
            opt("amount", number()), opt("pe", number()), opt("peTtm", number()),
            opt("pb", number()), opt("marketCap", number()), opt("eps", number()),
            opt("high52w", number()), opt("low52w", number()), opt("changePct", number()),
            opt("source", str())));
        component("KlineBar", obj(
            req("date", str()), req("open", number()), req("high", number()),
            req("low", number()), req("close", number()), req("volume", number()),
            req("amount", number())));
        component("Watchlist", obj(req("market", str()), req("stocks", arr(str()))));
        component("Alert", obj(
            req("code", str()), req("name", str()), req("targetPrice", number()),
            req("direction", str()), req("triggered", bool())));
        component("InvestorProfile", obj(
            req("userId", str()),
            req("riskTolerance", enumOf(List.of("CONSERVATIVE", "BALANCED", "AGGRESSIVE"))),
            req("horizon", enumOf(List.of("SHORT_TERM", "MEDIUM_TERM", "LONG_TERM"))),
            req("style", enumOf(List.of("VALUE", "GROWTH", "TREND"))),
            req("totalCapital", number()), req("maxSinglePosition", number()),
            req("createdAt", dateTime()), req("updatedAt", dateTime())));
        component("MemoryList", obj(
            req("count", integer()), req("entries", arr(freeform("记忆条目")))));
        component("PlaybookList", obj(
            req("account", str()), req("entries", arr(freeform("心法条目"))),
            req("notes", arr(str()))));
        component("ReportSummary", obj(
            req("reportId", str()), req("title", str()), req("indexed", bool()),
            req("createdAt", str())));
        component("ReportList", obj(
            req("account", str()), req("reports", arr(ref("ReportSummary")))));
    }

    // ── 长任务 / 回测 / 重放 ────────────────────────────────

    private static void defineRunsAndReplay() {
        op("GET", "/api/runs/{id}", "查询长任务 run 状态",
            ps(ApiParameter.path("id", "runId")), null,
            Map.of("200", ref("RunView")));
        op("POST", "/api/runs/{id}/cancel", "取消长任务 run",
            ps(ApiParameter.path("id", "runId")), null,
            Map.of("200", ref("RunCancel"), "409", ref("ErrorBody")));

        op("POST", "/api/diagnosis-replay/{code}", "提交单股 LLM 历史重放（异步）",
            ps(ApiParameter.path("code", "A 股代码"),
               ApiParameter.query("from", date(), false, "起始日 YYYY-MM-DD"),
               ApiParameter.query("to", date(), false, "截止日 YYYY-MM-DD")),
            null, Map.of("202", ref("ReplaySubmit"), "400", ref("ErrorBody")));
        op("POST", "/api/diagnosis-replay/batch/{market}", "提交自选股批量重放（异步）",
            ps(ApiParameter.path("market", "CN/US/HK"),
               ApiParameter.query("from", date(), false, "起始日"),
               ApiParameter.query("to", date(), false, "截止日")),
            null, Map.of("202", ref("ReplaySubmit"), "400", ref("ErrorBody")));
        op("GET", "/api/diagnosis-replay/runs/{runId}", "查询重放状态与结果",
            ps(ApiParameter.path("runId", "重放 runId")), null,
            Map.of("200", ref("ReplayRun")));
        op("GET", "/api/diagnosis-replay/runs/{runId}/csv", "导出重放结果 CSV",
            ps(ApiParameter.path("runId", "重放 runId")), null,
            Map.of("200", ref("ReplayCsv"), "409", ref("ErrorBody")));
        op("POST", "/api/diagnosis-replay/runs/{runId}/cancel", "取消重放",
            ps(ApiParameter.path("runId", "重放 runId")), null,
            Map.of("200", ref("RunCancel"), "409", ref("ErrorBody")));
    }

    private static void defineQuantAndStatus() {
        op("POST", "/api/backtest/run", "提交 quant 组合回测（异步）",
            ps(ApiParameter.query("strategy", str(), false, "策略 id，默认 momentum"),
               ApiParameter.query("topN", integer(), false, "最多持有几只"),
               ApiParameter.query("start", date(), false, "起始日"),
               ApiParameter.query("end", date(), false, "截止日"),
               ApiParameter.query("capital", number(), false, "初始资金")),
            null, Map.of("202", ref("QuantBacktestSubmit"),
                "400", ref("ErrorBody"), "429", ref("ErrorBody"), "503", ref("ErrorBody")));
        op("POST", "/api/backtest/cancel", "取消 quant 回测",
            ps(ApiParameter.query("runId", str(), true, "回测 runId")), null,
            Map.of("202", ref("QuantBacktestCancel"), "409", ref("ErrorBody")));
        op("GET", "/api/backtest/progress", "查询 quant 回测进度",
            ps(ApiParameter.query("runId", str(), true, "回测 runId")), null,
            Map.of("200", ref("QuantBacktestProgress")));
        op("GET", "/api/backtest/results", "最近回测结果列表",
            ps(ApiParameter.query("limit", integer(), false, "返回条数，默认 20")), null,
            Map.of("200", ref("ObjectList")));
        op("GET", "/api/backtest/results/{runId}", "按 runId 取回测结果",
            ps(ApiParameter.path("runId", "回测 runId")), null,
            Map.of("200", freeform("BacktestResult JSON")));
        op("GET", "/api/backtest/latest", "最近一次回测结果",
            ps(), null, Map.of("200", freeform("BacktestResult JSON")));

        op("GET", "/api/batch/status", "批量评分状态", ps(), null,
            Map.of("200", ref("BatchStatus")));
        op("POST", "/api/batch/run", "触发全量批量评分", ps(), null,
            Map.of("200", ref("BatchStatus"), "409", ref("ErrorBody")));
        op("DELETE", "/api/batch", "取消批量评分", ps(), null,
            Map.of("200", ref("SimpleStatus")));

        op("GET", "/api/precompute/status", "预计算状态", ps(), null,
            Map.of("200", ref("PrecomputeStatus")));
        op("POST", "/api/precompute/factor", "重建预计算（市场上下文/因子/技术指标）",
            ps(), null, Map.of("200", ref("SimpleStatus"), "409", ref("ErrorBody")));
        op("POST", "/api/precompute/tech", "只补技术指标", ps(), null,
            Map.of("200", ref("SimpleStatus")));
        op("POST", "/api/precompute/reset", "清空预计算数据", ps(), null,
            Map.of("200", ref("SimpleStatus")));
        op("POST", "/api/precompute/reset/tech", "清空技术指标", ps(), null,
            Map.of("200", ref("SimpleStatus")));

        op("GET", "/api/data/backfill/progress", "数据回填进度", ps(), null,
            Map.of("200", ref("BackfillStatus")));
        op("POST", "/api/data/backfill", "启动数据回填", ps(), null,
            Map.of("200", ref("BackfillStatus")));
        op("DELETE", "/api/data/backfill", "取消数据回填", ps(), null,
            Map.of("200", ref("SimpleStatus")));
    }

    // ── 对话 / 会话 ────────────────────────────────────────

    private static void defineChatAndSessions() {
        op("POST", "/api/chat", "发送一轮对话（同步）", ps(), ref("ChatRequest"),
            Map.of("200", ref("ChatReply"), "409", ref("ChatBusy"),
                "502", ref("ErrorBody")));
        op("POST", "/api/chat/async", "提交一轮对话（异步 202）", ps(), ref("ChatRequest"),
            Map.of("202", ref("ChatAccepted"), "409", ref("ChatRejected"),
                "429", ref("ChatRejected")));

        op("GET", "/api/sessions", "会话列表", ps(), null,
            Map.of("200", ref("SessionList")));
        op("GET", "/api/sessions/{id}/status", "会话运行状态",
            ps(ApiParameter.path("id", "会话 id")), null,
            Map.of("200", ref("SessionStatus"), "404", ref("ErrorBody")));
        op("GET", "/api/sessions/{id}/approvals/pending", "待审批批次",
            ps(ApiParameter.path("id", "会话 id")), null,
            Map.of("200", ref("ApprovalPending")));
        op("GET", "/api/sessions/{id}/questions", "问题列表",
            ps(ApiParameter.path("id", "会话 id"),
               ApiParameter.query("status", enumOf(List.of("pending", "answered", "withdrawn")),
                   false, "按状态过滤")),
            null, Map.of("200", ref("QuestionList"), "404", ref("ErrorBody")));
    }

    // ── 账本 / 诊断 ────────────────────────────────────────

    private static void defineLedgerAndDiagnosis() {
        op("GET", "/api/ledger/stats", "决策账本统计",
            ps(ApiParameter.query("source", str(), false, "diagnosis/backtest"),
               ApiParameter.query("account", str(), false, "只允许当前账户")), null,
            Map.of("200", ref("LedgerStats")));
        op("GET", "/api/ledger/pending", "待回填决策", ps(), null,
            Map.of("200", ref("LedgerPending")));
        op("GET", "/api/ledger/roles", "各分析师角色命中率",
            ps(ApiParameter.query("slice", str(), false, "统计切片")), null,
            Map.of("200", ref("LedgerRoles")));

        op("GET", "/api/analysis/{code}", "完整诊断（A 股）",
            ps(ApiParameter.path("code", "A 股代码")), null,
            Map.of("200", ref("DiagnosisView"), "503", ref("ErrorBody")));
        op("GET", "/api/analysis/{code}/latest", "最新一次诊断",
            ps(ApiParameter.path("code", "A 股代码"),
               ApiParameter.query("style", str(), false, "投资风格")), null,
            Map.of("200", ref("DiagnosisView"), "404", ref("ErrorBody")));
        op("GET", "/api/analysis/{code}/history", "诊断历史",
            ps(ApiParameter.path("code", "A 股代码"),
               ApiParameter.query("style", str(), false, "投资风格"),
               ApiParameter.query("limit", integer(), false, "返回条数，默认 10")), null,
            Map.of("200", ref("DiagnosisHistory")));
        op("GET", "/api/analysis/{code}/trend", "诊断趋势（与上次结论对比）",
            ps(ApiParameter.path("code", "A 股代码"),
               ApiParameter.query("investStyle", str(), false, "投资风格")), null,
            Map.of("200", ref("DiagnosisTrend")));
        op("POST", "/api/analysis/{code}/rerun", "重跑一次诊断",
            ps(ApiParameter.path("code", "A 股代码"),
               ApiParameter.query("mode", enumOf(List.of("full", "light")), false, "诊断档位"),
               ApiParameter.query("investStyle", str(), false, "投资风格")), null,
            Map.of("200", ref("RerunResult")));
    }

    // ── 行情 / 账户读模型 ─────────────────────────────────

    private static void defineMarketAndAccount() {
        op("GET", "/api/quote/{code}", "单只行情快照",
            ps(ApiParameter.path("code", "股票代码")), null,
            Map.of("200", ref("MarketQuote")));
        op("GET", "/api/quotes/batch", "批量行情快照",
            ps(ApiParameter.query("codes", str(), true, "逗号分隔的代码")), null,
            Map.of("200", arr(ref("MarketQuote"))));
        op("GET", "/api/quote/{code}/kline", "K 线序列",
            ps(ApiParameter.path("code", "股票代码"),
               ApiParameter.query("period", enumOf(List.of("1d", "1w", "1M")), false, "周期"),
               ApiParameter.query("limit", integer(), false, "返回根数")), null,
            Map.of("200", arr(ref("KlineBar"))));
        op("GET", "/api/watchlist/{market}", "自选列表",
            ps(ApiParameter.path("market", "CN/US/HK")), null,
            Map.of("200", ref("Watchlist")));
        op("GET", "/api/alerts", "预警列表", ps(), null,
            Map.of("200", arr(ref("Alert"))));
        op("GET", "/api/profile", "投资画像", ps(), null,
            Map.of("200", ref("InvestorProfile"), "404", ref("ErrorBody")));
        op("GET", "/api/memory", "反思记忆列表", ps(), null,
            Map.of("200", ref("MemoryList")));
        op("GET", "/api/playbook", "心法库",
            ps(ApiParameter.query("status", str(), false, "按状态过滤")), null,
            Map.of("200", ref("PlaybookList")));
        op("GET", "/api/reports", "报告列表", ps(), null,
            Map.of("200", ref("ReportList")));
        op("GET", "/api/reports/{id}", "报告详情",
            ps(ApiParameter.path("id", "报告 id")), null,
            Map.of("200", freeform("报告 JSON"), "404", ref("ErrorBody")));
    }

    // ── 构造辅助 ────────────────────────────────────────────

    private static void component(String name, Schema schema) {
        COMPONENTS.put(name, schema);
    }

    private static Schema ref(String name) { return Schemas.ref(name); }

    private static List<ApiParameter> ps(ApiParameter... params) {
        return params.length == 0 ? List.of() : List.of(params);
    }

    private static void op(String method, String path, String summary,
                           List<ApiParameter> params, Schema body,
                           Map<String, Schema> responses) {
        String key = key(method, path);
        if (OPERATIONS.put(key, new ApiOperation(method, path, summary, params, body,
                responses, null)) != null) {
            throw new IllegalStateException("重复的 API 契约: " + key);
        }
    }

    private static String key(String method, String path) {
        return method.toUpperCase(java.util.Locale.ROOT) + " " + path;
    }
}
