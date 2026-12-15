package com.jujin.agent.local.http.openapi;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.jujin.agent.local.http.openapi.Schemas.*;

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
        defineHostMeta();
        defineRunsAndReplay();
        defineQuantAndStatus();
        defineChatAndSessions();
        defineChatHistory();
        defineLedgerAndDiagnosis();
        defineMarketAndAccount();
        defineMemoryPlaybookCommandsAndMaintenance();
        defineMonitorAndMarketDetail();
        defineAnalysisQuantAndPm();
        defineSessionProfileAndSites();
        defineSettingsKeys();
        defineSetup();
        defineSearchIndicatorsAndMetrics();
        defineSchedulerAndDataOps();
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
        defineSearchIndicatorMetricComponents();
        component("ErrorBody", obj("统一错误体（框架 ErrorMapper 输出）",
            req("error", str()), req("code", str()),
            opt("details", mapOf(anyJson("细节值（校验字段、405 Allow 等）")))));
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
        component("BacktestLogRow", obj(
            "log.jsonl 的一行（BacktestResultRepository 写入的运行摘要）",
            req("runId", str()), req("strategy", str()), req("start", str()), req("end", str()),
            req("totalReturn", number()), req("annReturn", number()), req("sharpe", number()),
            req("maxDrawdown", number()), req("sortino", number()), req("calmar", number()),
            req("winRate", number()), req("trades", integer()), req("periods", integer()),
            req("timestamp", str()),
            req("realtimeSupplementedStocks", integer()),
            req("realtimeSupplementedDays", integer())));
        component("BacktestLogList", obj(req("results", arr(ref("BacktestLogRow")))));

        component("StockScore", obj(
            req("code", str()), req("name", str()), req("industry", str()),
            req("techScore", number()), req("fundamentalScore", number()),
            req("sentimentScore", number()), req("flowScore", number()),
            req("valueScore", number()), req("momentumScore", number()),
            req("garpScore", number()), req("aiguScore", number()),
            req("valuationScore", number()), req("roadmapStage", number()),
            req("bearStrike", number()), req("counterStrike", number()),
            req("consolZone", number()), req("aiguBase", number()),
            req("aiguBear", number()), req("aiguStrike", number()),
            req("aiguPullback", number())));
        component("BatchPick", obj(
            req("code", str()), req("name", str()), req("industry", str()),
            req("strategy", str()), req("score", number()), req("signal", str()),
            req("reason", str()), req("rank", integer()),
            req("techScore", number()), req("fundamentalScore", number())));
        component("BatchStrategyPicks", obj(
            req("strategy", str()), req("picks", arr(ref("BatchPick")))));
        component("BatchRecommendations", obj(
            req("date", date()), req("status", str()),
            req("overall", arr(ref("BatchPick"))),
            req("strategies", arr(ref("BatchStrategyPicks")))));
        component("BatchStatus", obj(
            req("date", date()), req("status", str()), req("totalScored", integer()),
            req("topCount", integer()), req("topScores", arr(ref("StockScore"))),
            req("running", bool())));
        component("PrecomputeStatus", obj(
            req("earliestDate", str()), req("latestDate", str()),
            req("tradingDays", integer()), req("totalFactorRows", integer()),
            req("running", bool()), req("phase", str()), req("totalStocks", integer()),
            req("doneStocks", integer()), req("progressPct", integer())));
        component("ChatRequest", obj(
            req("message", str()), opt("sessionId", str()), opt("hitl", bool())));
        component("Citation", obj(
            req("id", str()), req("url", str()), req("title", str()),
            req("siteName", str()), req("publishedAt", str()), req("summary", str()),
            req("startIndex", integer()), req("endIndex", integer())));
        component("ChatReply", obj(
            req("type", str()), req("sessionId", str()), req("turnId", str()),
            req("text", str()), req("awaitingUser", bool()), req("aborted", bool()),
            req("stop", str()), req("incomplete", bool()),
            req("citations", arr(ref("Citation")))));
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
        component("ApprovalCall", obj(
            req("callId", str()), req("tool", str()),
            req("args", mapOf(anyJson("工具参数值（由各工具自己的 schema 定义）"))),
            req("decision", str())));
        component("ApprovalBatch", obj(
            req("approvalId", str()), req("sessionId", str()), req("assistantText", str()),
            req("calls", arr(ref("ApprovalCall"))), req("decisions", mapOf(bool())),
            req("status", str()), req("createdAt", integer()), req("expiresAt", integer()),
            req("allDecided", bool())));
        component("ApprovalPending", obj(
            req("sessionId", str()), req("pending", bool()),
            opt("approval", ref("ApprovalBatch"))));
        component("Question", obj(
            req("questionId", str()), req("sessionId", str()), opt("turnId", str()),
            req("text", str()), req("options", arr(str())), req("status", str()),
            opt("answer", str()), req("createdAt", integer()), opt("answeredAt", integer())));
        component("QuestionList", obj(
            req("sessionId", str()), req("questions", arr(ref("Question")))));
        component("ApprovalDecision", obj(
            req("sessionId", str()), req("resumed", bool()), opt("turnId", str()),
            opt("text", str()), opt("awaitingUser", bool()), opt("stop", str()),
            opt("approval", ref("ApprovalBatch"))));
        component("RewindResult", obj(
            req("rewound", bool()), req("sessionId", str()), req("throughTurnId", str()),
            req("cutSeq", integer()), req("hiddenTurns", integer()), req("note", str())));
        component("QuestionAnswer", obj(
            req("sessionId", str()), req("question", ref("Question")),
            req("continued", bool()), opt("continuationError", str()),
            opt("continuationQueued", str())));
        component("QuestionWithdraw", obj(
            req("sessionId", str()), req("question", ref("Question"))));

        component("LedgerBucket", obj(
            req("key", str()), req("samples", integer()),
            req("directionHitRate", number()), req("excessHitRate", number()),
            req("avgRet", number()), req("avgExcess", number()), req("avgMae", number()),
            req("worstMae", number()), opt("avgConfidence", nullable(number())),
            req("sufficient", bool())));
        component("LedgerCalibration", obj(
            req("band", str()), req("samples", integer()),
            req("claimedAvgPercent", number()), req("actualHitRate", number()),
            req("sufficient", bool())));
        component("LedgerPendingRow", obj(
            req("diagnosisId", str()), req("asOf", date()), req("market", str()),
            req("ticker", str()), req("strategy", str()), req("decision", str()),
            req("position", number()), opt("confidence", nullable(number())),
            req("horizonDays", integer()), req("dueDate", date()),
            req("daysUntilDue", integer()), req("maturity", str()),
            req("quality", str()), opt("coverage", nullable(number()))));
        component("LedgerRoleRow", obj(
            req("role", str()), req("stance", str()), req("kind", str()),
            req("samples", integer()), req("hits", integer()), req("hitRate", number()),
            req("avgRet", number()), req("sufficient", bool())));
        component("LedgerStats", obj(
            req("totalRows", integer()), req("excludedRows", integer()),
            // 字典而不是自由对象：档位名会随数据出现新值，但每条的值恒为行数
            req("qualityCounts", mapOf(integer(), "质量档 → 行数")),
            req("unknownConfidenceRows", integer()),
            req("directionalTotal", integer()),
            req("byStrategy", arr(ref("LedgerBucket"))),
            req("byHorizon", arr(ref("LedgerBucket"))),
            req("calibration", arr(ref("LedgerCalibration"))),
            req("notes", arr(str())), req("account", str()), req("source", str())));
        component("LedgerPending", obj(
            req("account", str()), req("today", date()), req("count", integer()),
            req("pending", arr(ref("LedgerPendingRow")))));
        component("LedgerRoles", obj(
            req("account", str()), req("slice", str()),
            req("roles", arr(ref("LedgerRoleRow"))), req("notes", arr(str()))));

        component("AnalystReport", obj(
            req("role", str()), req("summary", str()), req("sentiment", str()),
            req("confidence", integer())));
        component("DiagnosisView", obj(
            req("ticker", str()), req("tickerName", str()), req("date", str()),
            req("decision", str()), req("confidence", number()),
            req("calibratedConfidence", number()), req("calibrationApplied", bool()),
            req("calibrationSamples", integer()), req("reasoning", str()),
            req("analystReports", arr(ref("AnalystReport"))),
            req("debateSummary", str()), req("investmentPlan", str()),
            req("tradingPlan", str()), req("riskDebateSummary", str()),
            req("position", number()), req("risk", str()), req("exitPlan", str()),
            req("stockholdersPlan", str()), opt("stockInfo", nullable(ref("StockInfoView"))),
            req("invalidation", str()), req("degraded", bool()),
            req("degradedReason", str())));
        component("StockIdentityView", obj(
            req("code", str()), req("name", str()), req("market", str())));
        component("StockInfoView", obj(
            "诊断附带的股票分类元数据（交易所/板块/地区/行业/概念）",
            req("identity", ref("StockIdentityView")),
            req("exchange", str()), req("board", str()), req("area", str()),
            req("industry", str()), req("conceptTags", arr(str()))));
        component("QuestionAnswerBody", obj(
            req("answer", str()), opt("continue", bool())));
        component("ApprovalDecisionBody", obj(
            req("callId", str()), req("granted", bool())));
        component("RewindBody", obj(
            req("throughTurnId", str()), opt("reason", str())));
        component("DiagnosisTrend", obj(
            req("code", str()), req("decision", str()), req("confidence", number()),
            req("calibratedConfidence", number()), req("calibrationApplied", bool()),
            req("calibrationSamples", integer()), req("position", number()),
            req("trend", str()), req("hasPrevious", bool())));
        component("DiagnosisHistoryRow", obj(
            req("code", str()), req("name", str()), req("date", str()),
            req("decision", str()), opt("confidence", nullable(integer())),
            opt("calibratedConfidence", nullable(integer())),
            opt("calibrationApplied", bool()),
            opt("calibrationSamples", nullable(integer())),
            opt("position", nullable(integer())), opt("reasoning", nullable(str())),
            opt("investStyle", str()), opt("timestamp", str())));
        component("DiagnosisHistory", obj(
            req("code", str()), req("style", str()), req("total", integer()),
            req("history", arr(ref("DiagnosisHistoryRow")))));
        component("RerunResult", obj(
            req("rerun", str()), req("decision", str()), req("confidence", number()),
            req("calibratedConfidence", number()), req("calibrationApplied", bool()),
            req("calibrationSamples", integer()), req("position", number())));

        component("MarketQuote", obj(
            "行情：缺失字段为 null（源相关），停牌/无成交时 volume 也是 null；"
                + "volume=手、amount=万元（全仓统一口径）",
            req("code", str()), req("name", str()), req("market", str()),
            opt("curPrice", nullable(number())), opt("lastClose", nullable(number())),
            opt("open", nullable(number())), opt("high", nullable(number())),
            opt("low", nullable(number())),
            opt("volume", nullable(integer("int64"), "成交量（手）")),
            opt("amount", nullable(number(), "成交额（万元）")),
            opt("pe", nullable(number())),
            opt("peTtm", nullable(number())), opt("pb", nullable(number())),
            opt("marketCap", nullable(number())), opt("eps", nullable(number())),
            opt("high52w", nullable(number())), opt("low52w", nullable(number())),
            opt("changePct", nullable(number())), opt("source", nullable(str()))));
        component("KlineBar", obj(
            req("date", str()), req("open", number()), req("high", number()),
            req("low", number()), req("close", number()),
            req("volume", number("成交量（手）")), req("amount", number("成交额（万元）"))));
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
        component("MemoryEntry", obj(
            req("ticker", str()), req("investStyle", str()), req("market", str()),
            req("date", str()), req("decision", str()), req("confidence", integer()),
            req("pending", bool()), req("rawReturn", str()), req("alphaReturn", str()),
            req("holdingDays", str()), req("reflection", str())));
        component("MemoryList", obj(
            req("count", integer()), req("entries", arr(ref("MemoryEntry")))));
        component("MemoryDetail", obj(
            "单条记忆：比列表条目多 position（当时建议仓位）与 reasoning（当时推理）",
            req("ticker", str()), req("investStyle", str()), req("market", str()),
            req("date", str()), req("decision", str()), req("confidence", integer()),
            req("position", integer()), req("reasoning", str()), req("pending", bool()),
            req("rawReturn", str()), req("alphaReturn", str()),
            req("holdingDays", str()), req("reflection", str())));
        component("MemoryReflect", obj(
            "复盘结果：reflected=false 表示早已复盘过、本次没有跑模型；两种结局都带当前条目",
            req("message", str()), req("reflected", bool()), req("entry", ref("MemoryDetail"))));

        component("PlaybookEntry", obj(
            "一条心法；avgRet/holdoutSamples/holdoutHitRate 为 null 表示没有这个数（不是 0）",
            req("id", str()), req("role", str()), req("slice", str()), req("stance", str()),
            req("status", str()), req("version", integer()), req("finding", str()),
            req("rule", str()), req("samples", integer()), req("hits", integer()),
            opt("avgRet", nullable(number())),
            opt("holdoutSamples", nullable(integer())),
            opt("holdoutHitRate", nullable(number())), req("verifyNote", str())));
        component("PlaybookList", obj(
            req("account", str()), req("entries", arr(ref("PlaybookEntry"))),
            req("notes", arr(str()))));
        component("PlaybookGenerate", obj(
            req("account", str()), req("scanned", integer()),
            req("created", integer()), req("skipped", integer())));
        component("PlaybookVerify", obj(
            "时间外检验；pass=false 时 holdout 两项为 null（样本不够，没有命中率可言）",
            req("id", str()), req("pass", bool()), req("note", str()),
            opt("holdoutSamples", nullable(integer())),
            opt("holdoutHitRate", nullable(number()))));
        component("PlaybookActivate", obj(
            req("id", str()), req("activated", bool()), req("note", str())));
        component("PlaybookRetire", obj(
            req("id", str()), req("retired", bool())));

        component("CommandDescriptor", obj(
            "命令声明：parametersSchema 是给调用方的 JSON Schema，data 不属于声明",
            req("id", str()), req("label", str()), req("description", str()),
            opt("whenToUse", str()),
            req("parametersSchema", mapOf(anyJson("JSON Schema 关键字"))),
            req("sensitivity", enumOf(List.of("READ", "NETWORK", "WRITE"))),
            req("costTier", enumOf(List.of("FREE", "CHEAP", "HEAVY"))),
            req("idempotent", bool()), req("mayNeedApproval", bool())));
        component("CommandList", obj(
            req("commands", arr(ref("CommandDescriptor"))), req("count", integer())));
        component("CommandResult", obj(
            "执行结果；status 是 ToolStatus 名，NEEDS_APPROVAL/DENIED 表示没有执行",
            req("command", str()), req("origin", str()),
            req("status", enumOf(List.of("OK", "PARTIAL", "FAILED", "NEEDS_APPROVAL", "DENIED"))),
            req("message", str()), req("data", mapOf(anyJson("载荷值"))),
            opt("detail", nullable(str()))));
        component("CommandNeedsApproval", obj(
            req("command", str()), req("status", str()), req("error", str()),
            req("sensitivity", str())));
        component("CommandAuditRow", obj(
            req("id", str()), req("command", str()), req("origin", str()),
            opt("idempotencyKey", nullable(str())), req("status", str()),
            req("message", str()), opt("detail", nullable(str())),
            req("data", mapOf(anyJson("载荷值"))), opt("createdAt", nullable(dateTime()))));
        component("CommandAudit", obj(
            req("account", str()), req("total", integer("int64")),
            req("limit", integer()), req("offset", integer()), req("count", integer()),
            req("hasMore", bool()), req("nextOffset", integer("int64")),
            req("audit", arr(ref("CommandAuditRow")))));

        component("LedgerImportResult", obj(
            req("account", str()), req("dir", str()), req("scanned", integer()),
            req("imported", integer()), req("skipped", integer())));
        component("LedgerBackfillResult", obj(
            "回填：skippedNotMature（没到期，正常）与 skippedNoData（拿不到行情，故障）分开计数",
            req("account", str()), req("today", date()), req("scanned", integer()),
            req("filled", integer()), req("skippedNotMature", integer()),
            req("skippedNoData", integer())));

        component("MessageBody", obj(req("message", str())));
        component("ErrorText", obj(req("error", str()), opt("code", str())));
        component("ReportSummary", obj(
            req("reportId", str()), req("title", str()), req("indexed", bool()),
            req("createdAt", str())));
        component("ReportList", obj(
            req("account", str()), req("reports", arr(ref("ReportSummary")))));
        component("ReportSourceCard", obj(
            req("id", str()), req("title", str()), req("url", str()),
            req("siteName", str()), req("publishedAt", str()), req("summary", str())));
        component("ReportDetail", obj(
            req("reportId", str()), req("title", str()), req("indexed", bool()),
            req("createdAt", str()), req("markdown", str()), req("sources", arr(str())),
            req("cards", arr(ref("ReportSourceCard")))));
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
            Map.of("200", ref("BacktestLogList")));
        op("GET", "/api/backtest/results/{runId}", "按 runId 取回测结果",
            ps(ApiParameter.path("runId", "回测 runId")), null,
            Map.of("200", mapOf(anyJson("结果字段值（config/metrics/records/trades）"))));
        op("GET", "/api/backtest/latest", "最近一次回测结果",
            ps(), null, Map.of("200", mapOf(anyJson("结果字段值（config/metrics/records/trades）"))));

        op("GET", "/api/batch/status", "批量评分状态", ps(), null,
            Map.of("200", ref("BatchStatus")));
        op("GET", "/api/batch/recommendations", "最新荐股（综合 + 分策略）", ps(), null,
            Map.of("200", ref("BatchRecommendations"), "404", ref("ErrorBody")));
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
            Map.of("200", ref("BackfillProgress")));
        op("POST", "/api/data/backfill", "启动历史数据回填（异步，立即返回进度）",
            ps(ApiParameter.query("phases", str(), false, "逗号分隔的阶段"),
               ApiParameter.query("codes", str(), false, "逗号分隔的代码；K 线窗口只支持全市场"),
               ApiParameter.query("since", date(), false, "起始日期"),
               ApiParameter.query("restart", bool(), false, "true=丢弃断点重新开始")), null,
            Map.of("200", ref("BackfillProgress"), "400", ref("ErrorText")));
        op("DELETE", "/api/data/backfill", "取消数据回填", ps(), null,
            Map.of("200", ref("BackfillStop")));
        op("POST", "/api/data/periods/rebuild", "由本地日线重建周/月线（异步）",
            ps(ApiParameter.query("codes", str(), false, "逗号分隔的代码；空=全市场")), null,
            Map.of("200", ref("BackfillProgress")));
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
        op("POST", "/api/sessions/{id}/questions/{questionId}/answer", "回答独立问题",
            ps(ApiParameter.path("id", "会话 id"), ApiParameter.path("questionId", "问题 id")),
            ref("QuestionAnswerBody"),
            Map.of("200", ref("QuestionAnswer"), "404", ref("ErrorBody"), "409", ref("ErrorBody")));
        op("POST", "/api/sessions/{id}/questions/{questionId}/withdraw", "撤回独立问题",
            ps(ApiParameter.path("id", "会话 id"), ApiParameter.path("questionId", "问题 id")),
            null, Map.of("200", ref("QuestionWithdraw"), "404", ref("ErrorBody"),
                "409", ref("ErrorBody")));
        op("POST", "/api/sessions/{id}/approvals/{approvalId}/decide",
            "HITL 单调用决策（整批决策后 resume）",
            ps(ApiParameter.path("id", "会话 id"),
               ApiParameter.path("approvalId", "审批批次 id")),
            ref("ApprovalDecisionBody"),
            Map.of("200", ref("ApprovalDecision"), "404", ref("ErrorBody"),
                "409", ref("ErrorBody")));
        op("POST", "/api/sessions/{id}/rewind", "消息级回退（只截断对话上下文）",
            ps(ApiParameter.path("id", "会话 id")), ref("RewindBody"),
            Map.of("200", ref("RewindResult"), "404", ref("ErrorBody"),
                "409", ref("ErrorBody")));
    }

    // ── 账本 / 诊断 ────────────────────────────────────────

    /** 对话历史（事件流投影）：字段与 ChatHandlers.GetHistory 对齐。 */
    private static void defineChatHistory() {
        component("ChatHistoryMessage", obj(
            req("role", str()), req("content", str()), req("at", dateTime()),
            opt("citations", arr(ref("Citation"))), opt("stop", str()), opt("kind", str()),
            opt("turnId", str()), opt("usable", bool())));
        component("RewindInfo", obj(
            req("throughTurnId", str()), req("cutSeq", integer()), req("hiddenTurns", integer()),
            req("hiddenMessageCount", integer()), req("at", dateTime())));
        component("ChatHistorySession", obj(
            req("sessionId", str()), req("updatedAt", dateTime()), req("messageCount", integer()),
            req("rawMessageCount", integer()), req("turnState", str()), req("visible", bool()),
            req("messages", arr(ref("ChatHistoryMessage"))),
            opt("rewoundThroughTurnId", str()), opt("rewoundAt", dateTime()),
            opt("hiddenTurns", integer()), opt("hiddenMessageCount", integer()),
            opt("rewind", ref("RewindInfo"))));
        component("ChatHistory", obj(
            req("userId", str()), req("sessions", arr(ref("ChatHistorySession")))));
        op("GET", "/api/chat/history", "对话历史（事件流投影）",
            ps(ApiParameter.query("includeArchived", bool(), false, "是否包含已归档会话")),
            null, Map.of("200", ref("ChatHistory")));
    }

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
            Map.of("200", ref("ReportDetail"), "404", ref("ErrorBody")));
    }

    // ── 记忆单条 / 心法 / 命令 / 维护 ──────────────────────

    /**
     * 这四组共用"一步一条"的写法：都是显式动作端点，请求体为空，参数全在 path/query。
     * 放到一个方法里是因为它们回答的是同一类问题 —— "运维/复盘时能手动做什么"。
     */
    private static void defineMemoryPlaybookCommandsAndMaintenance() {
        op("GET", "/api/memory/{code}", "单条记忆（含当时推理）",
            ps(ApiParameter.path("code", "股票代码"),
               ApiParameter.query("investStyle", str(), false, "投资风格")), null,
            Map.of("200", ref("MemoryDetail"), "404", ref("ErrorText")));
        op("POST", "/api/memory/{code}/reflect", "手动触发一次复盘",
            ps(ApiParameter.path("code", "股票代码"),
               ApiParameter.query("market", enumOf(List.of("CN", "US", "HK")), false, "市场"),
               ApiParameter.query("investStyle", str(), false, "投资风格")), null,
            Map.of("200", ref("MemoryReflect"), "404", ref("ErrorText")));
        op("DELETE", "/api/memory/{code}", "删除记忆条目",
            ps(ApiParameter.path("code", "股票代码"),
               ApiParameter.query("investStyle", str(), false, "投资风格")), null,
            Map.of("200", ref("MessageBody"), "404", ref("ErrorText")));

        op("POST", "/api/playbook/generate", "从判责生成心法候选", ps(), null,
            Map.of("200", ref("PlaybookGenerate")));
        op("POST", "/api/playbook/{id}/verify", "心法时间外检验",
            ps(ApiParameter.path("id", "心法 id")), null,
            Map.of("200", ref("PlaybookVerify"), "404", ref("ErrorText"),
                "409", ref("ErrorText")));
        op("POST", "/api/playbook/{id}/activate", "心法生效（下一轮诊断进 prompt）",
            ps(ApiParameter.path("id", "心法 id")), null,
            Map.of("200", ref("PlaybookActivate"), "409", ref("PlaybookActivate")));
        op("POST", "/api/playbook/{id}/retire", "撤回心法",
            ps(ApiParameter.path("id", "心法 id"),
               ApiParameter.query("reason", str(), false, "撤回原因")), null,
            Map.of("200", ref("PlaybookRetire"), "409", ref("PlaybookRetire")));

        op("GET", "/api/commands", "命令目录（Web/TUI/Agent 共用）", ps(), null,
            Map.of("200", ref("CommandList")));
        op("POST", "/api/commands/{id}", "执行一条命令（写命令需 confirm:true）",
            ps(ApiParameter.path("id", "命令 id")), mapOf(anyJson("参数值（含 confirm）")),
            Map.of("200", ref("CommandResult"), "400", ref("ErrorText"),
                "403", ref("CommandResult"), "404", ref("ErrorText"),
                "409", ref("CommandNeedsApproval"), "500", ref("CommandResult")));
        op("GET", "/api/commands/audit", "命令审计（当前账户）",
            ps(ApiParameter.query("limit", integer(), false, "条数，默认 50，上限 200"),
               ApiParameter.query("offset", integer(), false, "偏移"),
               ApiParameter.query("origin", enumOf(List.of("web", "tui", "agent")), false, "来源"),
               ApiParameter.query("command", str(), false, "按命令 id 过滤"),
               ApiParameter.query("status", str(), false,
                   "RUNNING/OK/PARTIAL/FAILED/NEEDS_APPROVAL/DENIED")), null,
            Map.of("200", ref("CommandAudit"), "400", ref("ErrorText")));

        op("POST", "/api/maintenance/ledger-import", "把旧记忆文件里的历史决策导入账本", ps(),
            null, Map.of("200", ref("LedgerImportResult")));
        op("POST", "/api/maintenance/ledger-backfill", "按真实日线回填到期账本行",
            ps(ApiParameter.query("today", date(), false, "覆盖“今天”（验证用）"),
               ApiParameter.query("account", str(), false, "只允许当前账户")), null,
            Map.of("200", ref("LedgerBackfillResult"), "400", ref("ErrorBody")));
    }

    // ── 监控 / 行情细节 / 目录 ────────────────────────────

    /**
     * 监控（系统能不能用）与行情细节（US/HK 行情、自选概览、对比、组合、情绪、预警）
     * 以及角色/能力目录。共同点：都是**读模型**，没有请求体，参数全在 path/query。
     */
    private static void defineMonitorAndMarketDetail() {
        // ── 监控 ──
        component("AnalysisHealth", obj(
            req("analysis", str()), req("llm", str()), req("llmStatus", str()),
            req("checkedAt", dateTime()), req("latencyMs", integer("int64")),
            req("httpStatus", integer()), req("markets", str())));
        component("HealthAll", obj(
            "总健康：键名保留 kline_store/news_cn 的历史下划线形状",
            req("server", str()), req("kline_store", str()), req("news_cn", str())));
        component("MonitorStats", obj(
            req("memoryEntries", integer()), req("markets", str())));

        component("DataFeedTopic", obj(
            opt("registered", nullable(bool())), opt("available", nullable(bool())),
            opt("error", nullable(str()))));
        component("DataFeedAdapter", obj(
            opt("enabled", nullable(bool())), req("topics", arr(str())),
            req("markets", arr(str())), req("failures", integer()),
            opt("lastFailure", nullable(str()))));
        component("DataFeedInfo", obj(
            "markets + 每个数据主题的可用性 + 每个适配器的注册情况（同一形状，不再按 detail 分叉）",
            req("markets", arr(str())), req("adapterCount", integer()),
            req("topics", mapOf(ref("DataFeedTopic"))),
            req("adapters", mapOf(ref("DataFeedAdapter")))));

        component("DataSourceInfo", obj(
            "运行时台账条目：静态描述 + 健康度；误差字段是脱敏摘要，时间字段是 ISO-8601",
            req("id", str()), req("provider", str()), req("mode", str()),
            req("asOf", str()), req("costTier", str()),
            req("topics", arr(str())), req("markets", arr(str())),
            req("writeBackMarkets", arr(str())),
            req("registrationOrder", integer()),
            req("available", bool()), req("circuitOpen", bool()),
            req("routingEnabled", bool()),
            req("consecutiveFailures", integer()), req("successCount", integer()),
            req("failureCount", integer()),
            opt("lastSuccess", nullable(str())), opt("lastFailure", nullable(str())),
            opt("lastLatencyMs", nullable(integer("int64"))),
            req("briefError", str()), opt("authEnv", nullable(str())), req("notes", str())));
        component("DataSourceLedger", obj(
            "profiles 是可用路由策略；sources 按注册顺序排列（registrationOrder 从 0 起）",
            req("profiles", arr(str())), req("sources", arr(ref("DataSourceInfo")))));

        component("StrategyCheck", obj(
            "ok=false 即被禁用；ok=true 仍可能有 warning",
            req("ok", bool()), req("status", str()),
            req("warnings", arr(str())), req("errors", arr(str()))));
        component("StrategyHealth", obj(
            req("mode", str()), req("disabled", arr(str())),
            req("strategies", mapOf(ref("StrategyCheck")))));

        component("PrecomputeReadiness", obj(
            req("ready", bool()), req("issues", arr(str())),
            req("readyFactors", mapOf(bool())), req("skippedFactors", mapOf(bool()))));
        component("PrecomputeTechStatus", obj(
            req("running", bool()), req("progressPct", integer()),
            req("totalStocks", integer()), req("doneStocks", integer())));

        component("Watch", obj(
            "盯盘：events/reviews 是会话事件原始载荷，数量已截断（20 / 5）",
            req("sessionId", str()), req("pending", integer()), req("running", bool()),
            req("reviewsToday", integer()), req("maxReviewsPerDay", integer()),
            req("lastReviewAt", str()),
            req("events", arr(ref("WatchEvent"))), req("reviews", arr(ref("WatchReview")))));
        component("WatchEvent", obj(
            req("eventId", str()), req("kind", str()), req("code", str()),
            req("name", str()), req("market", str()), req("source", str()),
            req("observedAt", str()), req("summary", str()),
            req("facts", mapOf(anyJson("事件标量值")))));
        component("WatchReview", obj(
            req("eventIds", arr(str())), req("ok", bool()), req("text", str()),
            opt("error", nullable(str())), opt("turnId", nullable(str())),
            req("startedAt", integer("int64")), req("finishedAt", integer("int64")),
            req("reviewedAt", str())));
        component("Pulse", obj(
            req("code", str()), req("market", str()),
            opt("quote", nullable(str())),
            opt("lastDiagnosis", nullable(ref("DiagnosisHistoryRow")))));

        // ── 行情细节 ──
        component("MarketOverviewRow", obj(
            "自选概览行；error 非空时行情与判断字段为 null（单只失败不拖垮整页）",
            req("code", str()), opt("name", nullable(str())),
            opt("price", nullable(number())), opt("changePct", nullable(number())),
            opt("pe", nullable(number())), opt("peTtm", nullable(number())),
            opt("lastDecision", nullable(str())), opt("lastDate", nullable(str())),
            opt("error", nullable(str()))));
        component("WatchlistOverview", obj(
            req("market", str()), req("count", integer()),
            req("stocks", arr(ref("MarketOverviewRow")))));
        component("Sentiment", obj(
            req("market", str()), req("total", integer()), req("bullish", integer()),
            req("bearish", integer()), req("neutral", integer()),
            req("temperature", str()), req("bullRatio", str())));
        component("AnalysisResultRow", obj(
            "一票一条的结论摘要（对比/批量共用）；error 非空表示该票诊断失败",
            req("code", str()), opt("name", nullable(str())),
            opt("decision", nullable(str())),
            opt("confidence", nullable(number())),
            opt("calibratedConfidence", nullable(number())),
            opt("calibrationApplied", nullable(bool())),
            opt("position", nullable(number())),
            opt("error", nullable(str()))));
        component("AnalysisCompare", obj(req("stocks", arr(ref("AnalysisResultRow")))));
        component("PortfolioHolding", obj(
            req("code", str()), req("name", str()), req("shares", integer()),
            req("costBasis", str())));
        component("PortfolioState", obj(
            "组合状态；金额是展示口径字符串（两位小数/带正号），不是再计算用数值",
            req("cash", str()), req("holdings", arr(ref("PortfolioHolding"))),
            req("trades", integer()), req("pnl", str()), req("pnlPct", str())));
        component("PortfolioExecute", obj(req("trade", str()), req("cash", str())));
        component("AlertAdded", obj(req("added", str()), req("target", str())));
        component("AlertRemoved", obj(req("removed", str())));
        component("WatchlistSaved", obj(req("saved", integer())));

        // ── 目录 ──
        component("Role", obj(
            req("id", str()), req("label", str()), req("responsibility", str()),
            req("identity", str()), req("markets", arr(str())),
            req("agentAccess", str()), req("kind", str())));
        component("RoleList", obj(
            req("roles", arr(ref("Role"))), req("count", integer())));
        component("AbilityTool", obj(
            req("name", str()), req("description", str()),
            opt("whenToUse", nullable(str())), req("sensitivity", str()),
            req("mayNeedApproval", bool())));
        component("Ability", obj(
            req("id", str()), req("name", str()), req("description", str()),
            opt("whenToUse", nullable(str())),
            req("tools", arr(ref("AbilityTool"))), req("toolCount", integer())));
        component("AbilityList", obj(
            req("abilities", arr(ref("Ability"))), req("abilityCount", integer()),
            req("toolCount", integer()), req("approvalRequired", arr(str()))));
        component("AbilityToolDetail", obj(
            req("name", str()), req("description", str()), req("sensitivity", str()),
            req("schema", mapOf(anyJson("JSON Schema 关键字")))));
        component("AbilityDetail", obj(
            req("id", str()), req("name", str()), req("description", str()),
            req("tools", arr(ref("AbilityToolDetail")))));

        // ── 监控操作 ──
        op("GET", "/api/watch", "事件盯盘状态（待复核/今日复核/最近事件）", ps(), null,
            Map.of("200", ref("Watch")));
        op("GET", "/api/analysis/health", "模型可用性探测", ps(), null,
            Map.of("200", ref("AnalysisHealth")));
        op("GET", "/api/health/all", "进程/本地存储/新闻缓存健康", ps(), null,
            Map.of("200", ref("HealthAll")));
        op("GET", "/api/datafeed", "数据源健康（主题 + 适配器）",
            ps(ApiParameter.query("detail", str(), false, "兼容参数：响应形状不再变化")), null,
            Map.of("200", ref("DataFeedInfo")));
        op("GET", "/api/data/sources", "运行时数据源台账（只读，按注册顺序）",
            ps(ApiParameter.query("topic", enumOf(java.util.Arrays.stream(
                    com.jujin.agent.storage.model.DataTopic.values()).map(Enum::name).toList()),
                    false, "按 DataTopic 过滤"),
               ApiParameter.query("market", enumOf(List.of("CN", "US", "HK")),
                    false, "按市场过滤")),
            null, Map.of("200", ref("DataSourceLedger"), "400", ref("ErrorBody")));
        op("GET", "/api/analysis/stats", "分析小统计（记忆条数/市场）", ps(), null,
            Map.of("200", ref("MonitorStats")));
        op("GET", "/api/strategy/health", "策略插件自检",
            ps(ApiParameter.query("mode", enumOf(List.of("quick", "full")), false, "检查深度")),
            null, Map.of("200", ref("StrategyHealth")));
        op("GET", "/api/precompute/readiness", "预计算前置数据就绪度",
            ps(ApiParameter.query("from", date(), false, "起始日期"),
               ApiParameter.query("to", date(), false, "结束日期")), null,
            Map.of("200", ref("PrecomputeReadiness"), "400", ref("ErrorBody")));
        op("GET", "/api/precompute/tech-status", "技术指标预计算进度", ps(), null,
            Map.of("200", ref("PrecomputeTechStatus")));
        op("GET", "/api/pulse/{code}", "单只票：行情原文 + 最近一次诊断",
            ps(ApiParameter.path("code", "股票代码")), null,
            Map.of("200", ref("Pulse")));

        // ── 行情细节操作 ──
        marketQuoteOps("us", "美股", "ticker");
        marketQuoteOps("hk", "港股", "code");
        op("GET", "/api/watchlist/overview/{market}", "自选概览（价格 + 最近判断）",
            ps(ApiParameter.path("market", "CN/US/HK")), null,
            Map.of("200", ref("WatchlistOverview"), "400", ref("ErrorText")));
        op("POST", "/api/watchlist/{market}", "保存自选代码",
            ps(ApiParameter.path("market", "CN/US/HK"),
               ApiParameter.query("stocks", str(), true, "逗号分隔的代码")), null,
            Map.of("200", ref("WatchlistSaved"), "400", ref("ErrorText")));
        op("POST", "/api/alerts", "新建价格预警",
            ps(ApiParameter.query("code", str(), true, "股票代码"),
               ApiParameter.query("target", number(), true, "目标价"),
               ApiParameter.query("direction", enumOf(List.of("above", "below")), false,
                   "触发方向，默认 above")), null,
            Map.of("200", ref("AlertAdded"), "400", ref("ErrorText")));
        op("DELETE", "/api/alerts", "删除预警（省略 code = 清空）",
            ps(ApiParameter.query("code", str(), false, "股票代码")), null,
            Map.of("200", ref("AlertRemoved")));
        op("GET", "/api/compare", "多只票同口径对比",
            ps(ApiParameter.query("codes", str(), true, "逗号分隔的代码")), null,
            Map.of("200", ref("AnalysisCompare"), "400", ref("ErrorText")));
        op("GET", "/api/portfolio", "虚拟组合状态", ps(), null,
            Map.of("200", ref("PortfolioState")));
        op("POST", "/api/portfolio/execute", "按诊断结论执行一次组合操作",
            ps(ApiParameter.query("code", str(), true, "股票代码")), null,
            Map.of("200", ref("PortfolioExecute"), "400", ref("ErrorText")));
        op("GET", "/api/sentiment/{market}", "自选股多空温度",
            ps(ApiParameter.path("market", "CN/US/HK")), null,
            Map.of("200", ref("Sentiment")));

        // ── 目录操作 ──
        op("GET", "/api/roles", "分析师角色目录", ps(), null,
            Map.of("200", ref("RoleList")));
        op("GET", "/api/abilities", "能力与工具清单", ps(), null,
            Map.of("200", ref("AbilityList")));
        op("GET", "/api/abilities/{id}/tools", "单个能力的工具明细（含参数 schema）",
            ps(ApiParameter.path("id", "能力 id")), null,
            Map.of("200", ref("AbilityDetail"), "400", ref("ErrorText")));
    }

    /** US/HK 四条行情路由形状相同（quote / batch / kline / watchlist），只有取数不同。 */
    private static void marketQuoteOps(String prefix, String marketLabel, String codeParam) {
        op("GET", "/api/" + prefix + "/quote/{" + codeParam + "}",
            marketLabel + "单只行情快照",
            ps(ApiParameter.path(codeParam, "股票代码")), null,
            Map.of("200", ref("MarketQuote"), "404", ref("ErrorText")));
        op("GET", "/api/" + prefix + "/quotes/batch",
            marketLabel + "批量行情快照",
            ps(ApiParameter.query("codes", str(), true, "逗号分隔的代码")), null,
            Map.of("200", arr(ref("MarketQuote")), "400", ref("ErrorText")));
        op("GET", "/api/" + prefix + "/kline/{" + codeParam + "}",
            marketLabel + " K 线序列",
            ps(ApiParameter.path(codeParam, "股票代码"),
               ApiParameter.query("bars", integer(), false, "返回根数"),
               ApiParameter.query("range", str(), false,
                   prefix.equals("hk") ? "Yahoo 档位：1mo/3mo/6mo/1y/max（bars 优先）" : "周期档位")),
            null, Map.of("200", arr(ref("KlineBar"))));
        op("GET", "/api/" + prefix + "/watchlist",
            marketLabel + "自选行情", ps(), null,
            Map.of("200", arr(ref("MarketQuote"))));
    }

    // ── 分析读模型 / 量化筛选 / PM 履历 ───────────────────

    /**
     * 分析读模型（最近/历史/批量/US-HK 诊断）与量化筛选（评分/选股/板块/筛选器），
     * 以及 PM 履历。共同点：都是读模型，数据来自账本、量化引擎与市场快照。
     */
    private static void defineAnalysisQuantAndPm() {
        // ── 分析读模型 ──
        component("AnalysisLatest", obj(
            req("total", integer()), req("buys", integer()), req("holds", integer()),
            req("sells", integer()), req("results", arr(ref("DiagnosisHistoryRow")))));
        component("AnalysisBatch", obj(
            req("market", str()), req("count", integer()),
            req("results", arr(ref("AnalysisResultRow")))));
        component("AnalysisBatchStatus", obj(
            req("style", str()), req("status", mapOf(bool()))));
        component("BatchStatusBody", obj(
            req("codes", arr(str())), opt("style", str())));

        // ── 量化：评分 / 选股 / 因子 ──
        component("AiguRuleView", obj(
            "规则引擎决策；批量评分接口为 null",
            req("action", str()), req("channel", str()), req("strength", number()),
            opt("stopLoss", nullable(number())), req("exitExisting", bool()),
            req("reason", str()), req("invalidation", arr(str()))));
        component("ScoredStock", obj(
            "评分 + 艾古规则决策；aiguRule 为规则优先选股结果，批量评分接口为 null",
            req("code", str()), req("name", str()), req("industry", str()),
            req("techScore", number()), req("fundamentalScore", number()),
            req("sentimentScore", number()), req("flowScore", number()),
            req("valueScore", number()), req("momentumScore", number()),
            req("garpScore", number()), req("aiguScore", number()),
            req("valuationScore", number()), req("roadmapStage", number()),
            req("bearStrike", number()), req("counterStrike", number()),
            req("consolZone", number()), req("aiguBase", number()),
            req("aiguBear", number()), req("aiguStrike", number()),
            req("aiguPullback", number()),
            req("aiguPattern", bool()), req("aiguFail", arr(str())),
            opt("aiguRule", nullable(ref("AiguRuleView")))));
        component("QuantBatchScores", obj(
            req("date", str()), req("count", integer()), req("strategy", str()),
            req("aiguGate", number()), req("aiguWeakZone", bool()),
            req("scores", arr(ref("ScoredStock")))));
        component("AiguSelection", obj(
            "规则优先选股；gate 仅兼容展示，gateApplied=false 表示旧 aiguScore 门槛未参与过滤",
            req("date", str()), req("gate", number()), req("weakZone", bool()),
            opt("contextDate", nullable(str())),
            opt("timingScore", nullable(number())),
            opt("drawdown60d", nullable(number())),
            req("ruleEngine", str()), req("gateApplied", bool()),
            req("considered", integer()), req("passed", integer()),
            req("avoided", integer()), req("watching", integer()),
            req("dataSkipped", integer()),
            req("selected", arr(ref("ScoredStock"))),
            req("rejected", arr(ref("ScoredStock")))));
        component("StrategyScores", obj(
            req("aigu", number()), req("value", number()),
            req("momentum", number()), req("garp", number())));
        component("FactorItem", obj(
            req("factor", str()), req("category", str()), req("weight", number()),
            opt("intensity", nullable(number())), req("direction", str())));
        component("FactorList", obj(
            req("count", integer()), req("items", arr(ref("FactorItem")))));
        component("StrategyScore", obj(
            "factors 与 factorGroups 互斥：带 strategy 时给该策略有权重的因子，否则给核心因子分组摘要",
            req("code", str()), req("name", str()), req("industry", str()),
            req("scores", ref("StrategyScores")),
            opt("strategy", nullable(str())), opt("strategyLabel", nullable(str())),
            opt("factors", nullable(ref("FactorList"))),
            opt("factorGroups", nullable(mapOf(arr(number())))),
            req("roadmapStage", number())));

        // ── 量化：筛选器 / 板块 ──
        component("ScreenSignal", obj(
            req("code", str()), req("screenerName", str()), req("score", number()),
            req("reason", str()), opt("signalDate", nullable(str()))));
        component("SectorEntry", obj(
            req("name", str()), req("changePct", number()),
            req("stockCount", integer()), req("leader", str())));
        component("SectorDay", obj(
            req("date", date()), req("sectors", arr(ref("SectorEntry")))));
        component("HottestSector", obj(
            req("name", str()), req("heat", integer()),
            req("appearanceDays", integer()), req("avgChangePct", number())));
        component("SectorTrend", obj(
            "staleDays 为 null 表示从未采集（不是 0 天）",
            req("source", str()), req("requestedSource", str()), req("type", str()),
            opt("asOf", nullable(date())), req("stale", bool()),
            opt("staleDays", nullable(integer("int64"))),
            req("days", arr(ref("SectorDay"))),
            req("hottest", arr(ref("HottestSector")))));
        component("AccelEntry", obj(
            req("name", str()), req("heat", integer()), req("delta", integer()),
            req("trend", str()), req("avgChange", number()),
            req("consecutiveDays", integer())));
        component("SectorAcceleration", obj(
            req("source", str()), req("requestedSource", str()), req("type", str()),
            req("days", integer()), opt("asOf", nullable(date())), req("stale", bool()),
            opt("staleDays", nullable(integer("int64"))),
            req("entries", arr(ref("AccelEntry")))));

        // ── PM 履历 ──
        component("PmRisk", obj(
            req("maxPositionPct", integer()), req("maxDrawdownPct", integer()),
            req("stopLossTolerancePct", integer())));
        component("PmProfile", obj(
            req("id", str()), req("label", str()), req("patron", str()),
            req("coreBelief", str()), req("decisionFrame", str()),
            req("adviceStyle", str()), req("risk", ref("PmRisk")),
            req("horizon", str())));
        component("PmTimelineRow", obj(
            "confidence 是当时的事实；calibratedConfidence 是读取时的视图（无自评置信度时为 null）",
            req("asOf", nullable(date())), req("ticker", str()), req("market", str()),
            req("decision", str()), req("position", integer()),
            req("confidence", nullable(number())),
            req("calibratedConfidence", nullable(number())),
            req("strategy", str()), req("quality", str()),
            opt("coverage", nullable(integer())),
            opt("horizonDays", nullable(integer())),
            opt("retAtHorizon", nullable(number())),
            opt("excessAtHorizon", nullable(number())),
            opt("mae", nullable(number())), req("backfilled", bool())));
        component("PmBucket", obj(
            req("range", str()), req("samples", integer()),
            req("hits", integer()), req("hitRate", number())));
        component("PmCalibration", obj(
            req("applicable", bool()), req("samples", integer()),
            req("verdict", str()), req("reliability", arr(ref("PmBucket")))));
        component("PmSelectionComparison", obj(
            req("threshold", number()), req("rawSelected", integer()),
            req("rawHitRate", nullable(number())),
            req("calibratedSelected", integer()),
            req("calibratedHitRate", nullable(number())), req("verdict", str())));
        component("PmSummary", obj(
            req("total", integer()), req("backfilled", integer()),
            req("excluded", integer()), req("qualityCounts", mapOf(integer())),
            req("unknownConfidence", integer()), req("byAction", mapOf(integer())),
            req("avgReturn", nullable(number())), req("hitRate", nullable(number())),
            req("verdict", str())));
        component("PmDossier", obj(
            req("account", str()), req("source", str()),
            req("profile", ref("PmProfile")),
            req("timeline", arr(ref("PmTimelineRow"))),
            req("calibration", ref("PmCalibration")),
            req("calibrationOutOfSample", ref("PmSelectionComparison")),
            req("calibrationEffect", ref("PmSelectionComparison")),
            req("summary", ref("PmSummary")), req("notes", arr(str()))));

        // ── 操作 ──
        op("GET", "/api/analysis/latest", "最近一日（含前一日）的诊断汇总",
            ps(ApiParameter.query("date", date(), false, "基准日期，默认今天")), null,
            Map.of("200", ref("AnalysisLatest"), "400", ref("ErrorBody")));
        op("GET", "/api/analysis/history", "按日期范围查诊断历史",
            ps(ApiParameter.query("from", date(), false, "起始日期，默认 7 天前"),
               ApiParameter.query("to", date(), false, "结束日期，默认今天")), null,
            Map.of("200", arr(ref("DiagnosisHistoryRow")), "400", ref("ErrorBody")));
        op("GET", "/api/analysis/batch/{market}", "自选股批量诊断",
            ps(ApiParameter.path("market", "CN/US/HK"),
               ApiParameter.query("mode", enumOf(List.of("full", "light")), false, "诊断档位")),
            null, Map.of("200", ref("AnalysisBatch"), "400", ref("ErrorBody")));
        op("POST", "/api/analysis/batch/status", "批量查询今天是否已诊断",
            ps(), ref("BatchStatusBody"),
            Map.of("200", ref("AnalysisBatchStatus"), "400", ref("ErrorBody")));
        op("GET", "/api/us/analysis/{ticker}", "美股完整诊断",
            ps(ApiParameter.path("ticker", "美股代码"),
               ApiParameter.query("mode", enumOf(List.of("full", "light")), false, "诊断档位"),
               ApiParameter.query("investStyle", str(), false, "投资风格")), null,
            Map.of("200", ref("DiagnosisView")));
        op("GET", "/api/hk/analysis/{code}", "港股完整诊断",
            ps(ApiParameter.path("code", "港股代码"),
               ApiParameter.query("mode", enumOf(List.of("full", "light")), false, "诊断档位"),
               ApiParameter.query("investStyle", str(), false, "投资风格")), null,
            Map.of("200", ref("DiagnosisView")));
        op("GET", "/api/pm/{style}", "PM 履历（身份 + 判断史 + 校准）",
            ps(ApiParameter.path("style", "投资风格"),
               ApiParameter.query("limit", integer(), false, "时间线展示条数"),
               ApiParameter.query("source", enumOf(List.of("diagnosis", "backtest")), false,
                   "数据来源，默认 diagnosis"),
               ApiParameter.query("account", str(), false, "只允许当前账户")), null,
            Map.of("200", ref("PmDossier"), "400", ref("ErrorBody")));
        op("GET", "/api/batch/scores", "某日评分明细",
            ps(ApiParameter.query("date", date(), false, "评分日期，默认今天"),
               ApiParameter.query("topN", integer(), false, "返回条数，默认 50"),
               ApiParameter.query("strategy", str(), false, "按策略排序")), null,
            Map.of("200", ref("QuantBatchScores"), "400", ref("ErrorBody")));
        op("GET", "/api/selection/aigu", "艾古实际可买清单",
            ps(ApiParameter.query("date", date(), false, "评分日期，默认今天"),
               ApiParameter.query("limit", integer(), false, "清单条数，默认 10"),
               ApiParameter.query("mode", str(), false, "只接受 current")), null,
            Map.of("200", ref("AiguSelection"), "400", ref("ErrorBody")));
        op("GET", "/api/strategy/score/{code}", "单票多策略评分 + 因子明细",
            ps(ApiParameter.path("code", "股票代码"),
               ApiParameter.query("strategy", str(), false, "策略 id（缺省给核心因子摘要）")),
            null, Map.of("200", ref("StrategyScore"), "400", ref("ErrorBody"),
                "404", ref("ErrorBody")));
        op("GET", "/api/screen", "选股器信号（自选股 MA 金叉）", ps(), null,
            Map.of("200", arr(ref("ScreenSignal"))));
        op("GET", "/api/sectors/trend", "板块走势 + 热度榜",
            ps(ApiParameter.query("source", str(), false, "数据源，默认 eastmoney"),
               ApiParameter.query("type", str(), false, "concept/industry，默认 concept"),
               ApiParameter.query("topN", integer(), false, "每日/热度榜条数，默认 10"),
               ApiParameter.query("days", integer(), false, "回看天数，默认 30"),
               ApiParameter.query("from", date(), false, "起始日期（优先于 days）"),
               ApiParameter.query("to", date(), false, "结束日期")), null,
            Map.of("200", ref("SectorTrend"), "400", ref("ErrorBody")));
        op("GET", "/api/sectors/acceleration", "板块加速/退潮榜",
            ps(ApiParameter.query("source", str(), false, "数据源，默认 eastmoney"),
               ApiParameter.query("type", str(), false, "concept/industry，默认 concept"),
               ApiParameter.query("days", integer(), false, "回看天数，默认 7"),
               ApiParameter.query("topN", integer(), false, "条数，默认 20")), null,
            Map.of("200", ref("SectorAcceleration"), "400", ref("ErrorBody")));
    }

    // ── 会话控制 / 画像 / 站点 ─────────────────────────────

    /**
     * 会话控制（停止/继续/补充/授权/归档/恢复/永久删除）、画像写入、站点配方、
     * 内容索引修复历史 —— P2-2 最后一批 **JSON** 路由。
     *
     * <p>动作端点返回的是**回执**而不是错误体：失败也用同一外壳 + 稳定 `code`，
     * 客户端据此区分"没做"与"做了但结果不可确认"。
     */
    private static void defineSessionProfileAndSites() {
        component("SessionInterrupted", obj(
            req("sessionId", str()), req("requested", bool()),
            req("wasRunning", bool()), req("queuePaused", bool())));
        component("SessionContinued", obj(
            req("sessionId", str()), req("resumed", bool()), req("queued", integer())));
        component("SessionSteered", obj(
            "mode：steered/queued/turn/unknown/rejected；rejected 用 retryable 区分改内容或稍后重试",
            req("sessionId", str()),
            req("mode", enumOf(List.of("steered", "queued", "turn", "unknown", "rejected"))),
            opt("steerId", nullable(str())),
            opt("position", nullable(integer())),
            opt("reason", nullable(str())),
            req("retryable", bool()),
            opt("error", nullable(str()))));
        component("ToolGrant", obj(
            req("sessionId", str()), req("tool", str()), req("granted", bool()),
            req("grantedTools", arr(str()))));
        component("SessionArchived", obj(
            "归档回执；失败时 archived/alreadyArchived 等为 null，code 说明原因",
            req("success", bool()), opt("archived", nullable(bool())),
            opt("alreadyArchived", nullable(bool())), opt("sessionId", nullable(str())),
            opt("nextSessionId", nullable(str())),
            opt("messageCount", nullable(integer())),
            opt("queued", nullable(integer())),
            opt("reason", nullable(str())), opt("code", nullable(str()))));
        component("SessionRestored", obj(
            req("success", bool()), opt("restored", nullable(bool())),
            opt("alreadyVisible", nullable(bool())), opt("sessionId", nullable(str())),
            opt("reason", nullable(str())), opt("code", nullable(str()))));
        component("SessionPurged", obj(
            "永久删除回执（不可恢复）",
            req("success", bool()), opt("purged", nullable(bool())),
            opt("sessionId", nullable(str())),
            opt("messageCount", nullable(integer())),
            opt("queued", nullable(integer())),
            opt("reason", nullable(str())), opt("code", nullable(str()))));

        component("SteerBody", obj(
            req("message", str()), opt("hitl", bool())));
        component("ToolGrantBody", obj(
            req("tool", str()), req("granted", bool())));

        component("Site", obj(
            "站点配方；url 是带 {name} 占位的模板",
            req("id", str()), req("title", str()), req("url", str()),
            req("params", arr(str())),
            req("source", enumOf(List.of("builtin", "user")))));
        component("SiteList", obj(req("sites", arr(ref("Site")))));
        component("SiteSaved", obj(req("id", str()), req("saved", bool())));
        component("SiteDeleted", obj(req("id", str()), req("deleted", bool())));
        component("SiteVerified", obj(
            "试抓结果；suspect 非空 = 内容像反爬页/JS 空壳，ok 才表示真的能抓",
            req("url", str()), req("status", integer()),
            opt("title", nullable(str())),
            req("chars", integer()), opt("suspect", nullable(str())),
            req("ok", bool()), req("snippet", str())));
        component("SiteSaveBody", obj(
            req("url", str()), opt("title", str()), opt("params", arr(str()))));
        component("SiteVerifyBody", obj(
            "两种姿势：给 id（验证已保存的）或给 url 草稿模板",
            opt("id", str()), opt("url", str()), opt("params", arr(str())),
            opt("values", mapOf(str()))));

        component("ProfileUpdateBody", obj(
            "缺省字段用默认值；传了非法枚举值一律 400",
            opt("userId", str()),
            opt("riskTolerance", enumOf(List.of("CONSERVATIVE", "BALANCED", "AGGRESSIVE"))),
            opt("horizon", enumOf(List.of("SHORT_TERM", "MEDIUM_TERM", "LONG_TERM"))),
            opt("style", enumOf(List.of("VALUE", "GROWTH", "TREND"))),
            opt("totalCapital", number()), opt("maxSinglePosition", number())));
        component("SuccessBody", obj(req("success", bool())));

        component("RepairRow", obj(
            req("runId", str()), req("at", dateTime()), req("code", str()),
            opt("key", nullable(str())), opt("detail", nullable(str())),
            req("remainingIssues", integer())));
        component("RepairList", obj(
            req("account", str()), req("total", integer()), req("limit", integer()),
            req("offset", integer()), req("codes", arr(str())),
            req("count", integer()), req("repairs", arr(ref("RepairRow")))));

        // ── 会话控制 ──
        op("POST", "/api/sessions/{id}/interrupt", "停止当前轮并暂停队列",
            ps(ApiParameter.path("id", "会话 id")), null,
            Map.of("202", ref("SessionInterrupted"), "400", ref("ErrorBody")));
        op("POST", "/api/sessions/{id}/continue", "解除队列暂停并继续消费",
            ps(ApiParameter.path("id", "会话 id")), null,
            Map.of("202", ref("SessionContinued"), "400", ref("ErrorBody")));
        op("POST", "/api/sessions/{id}/steer", "运行中补充一句（steered/queued/turn/unknown）",
            ps(ApiParameter.path("id", "会话 id")), ref("SteerBody"),
            Map.of("200", ref("SessionSteered"), "202", ref("SessionSteered"),
                "400", ref("SessionSteered"), "429", ref("SessionSteered"),
                "503", ref("SessionSteered")));
        op("POST", "/api/sessions/{id}/approvals", "授予/撤销会话级工具授权",
            ps(ApiParameter.path("id", "会话 id")), ref("ToolGrantBody"),
            Map.of("200", ref("ToolGrant"), "400", ref("ErrorBody")));
        op("DELETE", "/api/chat/session", "归档当前会话（给可写的新会话 id）",
            ps(ApiParameter.query("sessionId", str(), false, "缺省 = main")), null,
            Map.of("200", ref("SessionArchived"), "404", ref("SessionArchived"),
                "409", ref("SessionArchived"), "500", ref("SessionArchived")));
        op("POST", "/api/chat/session/restore", "恢复已归档会话",
            ps(ApiParameter.query("sessionId", str(), false, "缺省 = main")), null,
            Map.of("200", ref("SessionRestored"), "404", ref("SessionRestored"),
                "500", ref("SessionRestored")));
        op("DELETE", "/api/chat/session/permanent", "永久删除已归档会话（不可恢复）",
            ps(ApiParameter.query("sessionId", str(), true, "必须显式指定"),
               ApiParameter.query("confirm", str(), true, "必须为 true")), null,
            Map.of("200", ref("SessionPurged"), "400", ref("SessionPurged"),
                "404", ref("SessionPurged"), "409", ref("SessionPurged"),
                "500", ref("SessionPurged")));

        // ── 画像 / 站点 ──
        op("PUT", "/api/profile", "保存用户画像", ps(), ref("ProfileUpdateBody"),
            Map.of("200", ref("SuccessBody"), "400", ref("ErrorBody"),
                "409", ref("ErrorBody")));
        op("GET", "/api/sites", "站点配方列表（内置 + 用户）", ps(), null,
            Map.of("200", ref("SiteList")));
        op("PUT", "/api/sites/{id}", "保存站点配方",
            ps(ApiParameter.path("id", "站点 id")), ref("SiteSaveBody"),
            Map.of("200", ref("SiteSaved"), "400", ref("ErrorBody")));
        op("DELETE", "/api/sites/{id}", "删除站点配方",
            ps(ApiParameter.path("id", "站点 id")), null,
            Map.of("200", ref("SiteDeleted"), "400", ref("ErrorBody")));
        op("POST", "/api/sites/verify", "试抓一次（不落盘）", ps(), ref("SiteVerifyBody"),
            Map.of("200", ref("SiteVerified"), "400", ref("ErrorBody"),
                "404", ref("ErrorBody"), "502", ref("ErrorBody")));

        // ── 内容索引维护 ──
        op("GET", "/api/content-index/repairs", "索引修复历史",
            ps(ApiParameter.query("limit", integer(), false, "条数，默认 20，上限 500"),
               ApiParameter.query("offset", integer(), false, "偏移"),
               ApiParameter.query("code", str(), false, "按动作码过滤")), null,
            Map.of("200", ref("RepairList")));
    }

    // ── 设置页：密钥录入 ──────────────────────────────────

    /**
     * 设置页的密钥读写。响应**只回掩码与来源**，完整密钥只在 PUT 请求体里出现一次；
     * 保存写 config.json，值在构造期注入，因此 `restartRequired` 恒为 true。
     */
    private static void defineSettingsKeys() {
        component("SettingKey", obj(
            "一个配置项的当前状态。secret=true 时只有 masked（前后各 4 位），value 为空；"
                + "secret=false 时 value 是明文（模型/网关）。"
                + "scope=global（共享配置，重启生效）或 account（当前账户覆盖，立即生效）",
            req("key", str()), req("label", str()), req("usage", str()),
            req("requiredFor", str()), req("hint", str()), req("scope", str()),
            req("secret", bool()), req("configured", bool()), req("source", str()),
            req("value", str()), req("masked", str()), req("immediate", bool())));
        component("SettingKeys", obj(
            req("configPath", str()), req("accountId", nullable(str())), req("cloud", bool()),
            req("restartRequired", bool()), req("fields", arr(ref("SettingKey")))));
        component("SettingKeysSaved", obj(
            req("saved", bool()), req("restartRequired", bool()),
            req("configPath", str()), req("accountId", nullable(str())),
            req("scope", str()), req("fields", arr(ref("SettingKey")))));
        component("SettingsKeysBody", obj(
            "scope 缺省 global；account 接受 3 个密钥 + LLM_BASE_URL / LLM_BACKUP_URL / "
                + "LLM_FAST_MODEL / LLM_DEEP_MODEL。values 里的空串表示不改；删除必须显式放进 clear",
            opt("scope", str()), opt("values", mapOf(str())), opt("clear", arr(str()))));

        op("GET", "/api/settings/keys", "密钥配置状态（global + 当前账户，掩码 + 生效来源）", ps(), null,
            Map.of("200", ref("SettingKeys")));
        op("PUT", "/api/settings/keys", "保存/清除密钥与 LLM 模型/网关"
                + "（global 写 config.json 重启生效；account 立即生效）", ps(), ref("SettingsKeysBody"),
            Map.of("200", ref("SettingKeysSaved"), "400", ref("ErrorBody"),
                "409", ref("ErrorBody"), "500", ref("ErrorBody")));
    }

    // ── 单机首启向导 ───────────────────────────────────────

    private static void defineHostMeta() {
        component("HostAuth", obj(
            req("mode", str()), opt("login", str()), opt("refresh", str()),
            opt("logout", str()), opt("me", str())));
        component("HostSse", obj(req("events", str()), req("auth", str())));
        component("HostLimits", obj(req("maxDiagnosisCodes", integer())));
        component("HostServer", obj(req("version", str())));
        component("HostProfile", obj(
            "客户端 Host Profile：local/cloud 的 API 基址、鉴权、SSE 与能力集",
            req("schemaVersion", integer()), req("host", str()), req("apiBase", str()),
            req("auth", ref("HostAuth")), req("sse", ref("HostSse")),
            req("capabilities", arr(str())), req("limits", ref("HostLimits")),
            req("server", ref("HostServer"))));
        op("GET", "/meta", "客户端 Host Profile 发现（无需鉴权）", ps(), null,
            Map.of("200", ref("HostProfile")));
    }

    private static void defineSetup() {
        component("SetupHealth", obj(
            req("status", str()),
            req("latencyMs", integer()),
            req("detail", str())));
        component("SetupLlm", obj(
            "configured 只等于当前生效 key 非空（与 LlmGateFilter 同源）；"
                + "health/verified/attention 是建议性信息，不阻塞聊天",
            req("configured", bool()), req("keySource", str()),
            req("baseUrl", str()), req("backupConfigured", bool()),
            req("fastModel", str()), req("deepModel", str()),
            req("health", ref("SetupHealth")),
            req("verified", mapOf(bool())),
            req("attention", str())));
        component("SetupBackfill", obj(
            req("status", str()), req("running", bool()), req("percent", integer()),
            opt("currentWindow", nullable(str())), opt("updatedAt", nullable(str()))));
        component("SetupQuote", obj(
            req("codes", integer()), opt("latest", nullable(str()))));
        component("SetupData", obj(
            req("backfill", ref("SetupBackfill")), req("quote", ref("SetupQuote")),
            req("stockIndexCodes", integer())));
        component("SetupStatus", obj(
            req("available", bool()), req("profile", str()),
            req("accountId", nullable(str())), req("llm", ref("SetupLlm")),
            req("data", ref("SetupData")), req("setupRequired", bool()),
            req("nextStep", str())));
        component("SetupLlmTestBody", obj(
            "baseUrl 与当前生效网关不同时必须同时带 apiKey；空 key = 只测当前网关",
            opt("baseUrl", str()), opt("fastModel", str()), opt("deepModel", str()),
            opt("apiKey", str())));
        component("SetupCheck", obj(
            req("tier", str()), req("model", str()), req("ok", bool()),
            req("httpStatus", integer()), req("latencyMs", integer()),
            opt("finishReason", nullable(str())), opt("errorKind", nullable(str())),
            req("message", str())));
        component("SetupLlmTestResult", obj(
            req("ok", bool()), req("checks", arr(ref("SetupCheck"))),
            req("message", str())));

        op("GET", "/api/setup/status",
            "单机首启状态（local + loopback；默认零网络，probe=1 才探测 /models）",
            ps(ApiParameter.query("probe", bool(), false, "1=执行 /models 健康探测")), null,
            Map.of("200", ref("SetupStatus"), "404", ref("ErrorBody")));
        op("POST", "/api/setup/llm/test",
            "测试 LLM 网关/模型（不落库、不返回上游 body、不记录 key）",
            ps(), ref("SetupLlmTestBody"),
            Map.of("200", ref("SetupLlmTestResult"), "400", ref("ErrorBody"),
                "404", ref("ErrorBody"), "409", ref("ErrorBody"),
                "500", ref("ErrorBody")));
    }

    // ── 搜索 / 指标 / 系统指标 ─────────────────────────────

    private static void defineSearchIndicatorMetricComponents() {
        component("SearchHit", obj(
            req("code", str()), req("name", str()), req("market", str()),
            // 只有基础索引、没有核心档案时这三个为空
            opt("exchange", nullable(str())), opt("board", nullable(str())),
            opt("area", nullable(str()))));
        component("SearchResponse", obj(
            req("query", str()), req("count", integer()), req("results", arr(ref("SearchHit")))));

        component("IndicatorRow", obj(
            "指标行：date 恒有，其余按指标而定（macd / rsi / kdj / boll / ma）",
            req("date", date()),
            opt("dif", number()), opt("dea", number()), opt("macdHist", number()),
            opt("rsi", number()),
            opt("k", number()), opt("d", number()), opt("j", number()),
            opt("upper", number()), opt("middle", number()), opt("lower", number()),
            opt("bandwidth", number()),
            opt("ma5", number()), opt("ma10", number()), opt("ma20", number()),
            opt("ma60", number())));
        component("IndicatorSeries", obj(
            "指标响应；未知指标时 indicator=null、data=[]、error 为原因（仍是 200）",
            opt("indicator", nullable(str())), req("data", arr(ref("IndicatorRow"))),
            opt("error", nullable(str()))));

        component("CacheStats", obj(
            req("hits", integer("int64")), req("misses", integer("int64")),
            req("hitRate", number())));
        component("Latency", obj(
            req("count", integer("int64")), req("avgMs", integer("int64")),
            req("minMs", integer("int64")), req("maxMs", integer("int64"))));
        component("SystemReport", obj(
            req("uptime", str()), req("startTime", str()),
            req("cache", obj(req("hitRate", number()), req("totalHits", integer("int64")),
                req("totalMisses", integer("int64")),
                req("byType", mapOf(ref("CacheStats"))))),
            req("adapters", mapOf(ref("Latency"))),
            req("diagnosis", obj(req("total", integer("int64")), req("success", integer("int64")),
                req("failed", integer("int64")), req("successRate", number()),
                req("lastDurationMs", integer("int64")))),
            req("llm", obj(req("tokensUsed", integer("int64")), req("estimatedCost", str()))),
            opt("dataCollection", nullable(obj(req("lastTime", str()),
                req("stockCount", integer("int64")), req("durationMs", integer("int64")))))));

        component("RoleUsage", obj(
            req("requests", integer("int64")), req("promptTokens", integer("int64")),
            req("cacheHitRate", number()), req("avgFirstTokenMs", number())));
        component("LlmReport", obj(
            req("requests", integer("int64")), req("promptTokens", integer("int64")),
            req("completionTokens", integer("int64")),
            req("cacheCreationTokens", integer("int64")),
            req("cacheHitTokens", integer("int64")), req("cacheMissTokens", integer("int64")),
            req("serverToolCalls", integer("int64")),
            req("cacheHitRate", number()), req("firstTokenSamples", integer("int64")),
            req("avgFirstTokenMs", number()), req("maxFirstTokenMs", integer("int64")),
            req("byModel", mapOf(integer("int64"))),
            req("byRole", mapOf(ref("RoleUsage"))),
            req("note", arr(str()))));

        component("SimDrift", obj(req("sim", number()), req("drift", number())));
        component("DebateRow", obj(
            req("code", str()), req("round", integer()), req("bullBearSim", number()),
            req("roundDriftSim", number()), req("kind", str())));
        component("DebateReport", obj(
            req("rounds", integer("int64")), req("avgBullBearSim", number()),
            req("avgRoundDriftSim", number()),
            req("debate", ref("SimDrift")), req("risk", ref("SimDrift")),
            req("detail", arr(ref("DebateRow"))), req("note", arr(str()))));

        component("KindCount", obj(
            req("kind", str()), req("n", integer("int64")), req("automatable", bool())));
        component("InvalidationReport", obj(
            req("conditions", integer("int64")), req("byKind", arr(ref("KindCount"))),
            req("automatable", integer("int64")), req("automatableRatio", number()),
            req("sampleSufficient", bool()), req("note", arr(str()))));

        component("ChannelPolicy", obj(
            req("channel", str()), req("ratePerSecond", number()),
            req("timeoutSeconds", integer("int64")), req("maxAttempts", integer()),
            req("backoffMs", integer("int64"))));
        component("ChannelObserved", obj(
            req("host", str()), req("ratePerSecond", number()),
            req("requests", integer("int64")), req("status429", integer("int64")),
            req("status403", integer("int64")), req("errors", integer("int64")),
            req("avgMillis", integer("int64"))));
        component("ChannelsReport", obj(
            req("policies", mapOf(ref("ChannelPolicy"))),
            req("observed", arr(ref("ChannelObserved"))), req("blocked", bool())));

        component("StaleEntry", obj(
            req("evidenceId", str()), req("tool", str()), req("freshness", str()),
            req("ttl", str()), req("ageSeconds", integer("int64")), req("state", str())));
        component("SessionFreshness", obj(
            req("sessionId", str()), req("title", str()), req("status", str()),
            req("staleEvidence", integer()), req("staleRealtime", integer()),
            req("alerts", integer()),
            opt("lastAlertAt", nullable(integer("int64"))),
            opt("lastAlertAgeMs", nullable(integer("int64"))),
            req("staleEntries", arr(ref("StaleEntry")))));
        component("FreshnessSummary", obj(
            req("sessions", integer()), req("healthy", integer()), req("warning", integer()),
            req("critical", integer()), req("staleEvidence", integer()),
            req("staleRealtime", integer()), req("alerts", integer()),
            opt("lastAlertAt", nullable(integer("int64")))));
        component("ToolFreshnessReport", obj(
            req("checkedAt", dateTime()), req("accountId", str()),
            req("summary", ref("FreshnessSummary")),
            req("sessions", arr(ref("SessionFreshness")))));
    }

    private static void defineSearchIndicatorsAndMetrics() {
        op("GET", "/api/search", "股票搜索（代码 / 名称 / 拼音）",
            ps(ApiParameter.query("q", str(), true, "查询词"),
               ApiParameter.query("limit", integer(), false, "返回条数，默认 10（上限 20）")),
            null, Map.of("200", ref("SearchResponse")));

        op("GET", "/api/cn/indicator/{code}/{name}", "A 股技术指标",
            ps(ApiParameter.path("code", "股票代码"),
               ApiParameter.path("name", "macd / rsi / kdj / boll / ma"),
               ApiParameter.query("days", integer(), false, "回看天数，默认 120")),
            null, Map.of("200", ref("IndicatorSeries")));
        op("GET", "/api/us/indicator/{ticker}/{name}", "美股技术指标",
            ps(ApiParameter.path("ticker", "股票代码"),
               ApiParameter.path("name", "macd / rsi / kdj / boll / ma"),
               ApiParameter.query("bars", integer(), false, "K 线根数，默认 120")),
            null, Map.of("200", ref("IndicatorSeries")));
        op("GET", "/api/hk/indicator/{code}/{name}", "港股技术指标",
            ps(ApiParameter.path("code", "股票代码"),
               ApiParameter.path("name", "macd / rsi / kdj / boll / ma"),
               ApiParameter.query("bars", integer(), false, "K 线根数（优先于 range）"),
               ApiParameter.query("range", str(), false, "Yahoo 档位，默认 6mo")),
            null, Map.of("200", ref("IndicatorSeries")));

        op("GET", "/api/metrics", "系统指标（缓存/适配器/诊断/成本/采集）", ps(), null,
            Map.of("200", ref("SystemReport")));
        op("GET", "/api/metrics/llm", "LLM 用量与前缀缓存命中（总览 + 按模型/节点）", ps(), null,
            Map.of("200", ref("LlmReport")));
        op("GET", "/api/metrics/debate", "辩论收敛度（多空/风险分开）", ps(), null,
            Map.of("200", ref("DebateReport")));
        op("GET", "/api/metrics/invalidation", "失效条件种类分布（可自动判定占比）", ps(), null,
            Map.of("200", ref("InvalidationReport")));
        op("GET", "/api/metrics/channels", "数据渠道限流规则与实际压力", ps(), null,
            Map.of("200", ref("ChannelsReport")));
        op("GET", "/api/metrics/tool-freshness", "当前账户各会话的工具证据健康", ps(), null,
            Map.of("200", ref("ToolFreshnessReport")));
    }

    // ── 调度 / 数据运维 ─────────────────────────────────────

    private static void defineSchedulerAndDataOps() {
        // 组件
        component("SchedulerRecentRun", obj(
            req("job", str()), req("runId", str()), req("owner", str()),
            req("startedAt", str()), opt("finishedAt", nullable(str())),
            req("status", str()), opt("error", nullable(str()))));
        component("SchedulerTask", obj(
            req("id", str()), req("cron", str()), req("nextRun", str()),
            opt("lastRan", nullable(str())),
            opt("lastDurationMs", nullable(integer("int64"))),
            opt("lastOk", nullable(bool()))));
        component("SchedulerStatus", obj(
            req("running", bool()), req("mode", str()), req("leader", bool()),
            req("owner", nullable(str())), req("leaseExpiresAt", nullable(str())),
            req("accepting", bool()), req("recentRuns", arr(ref("SchedulerRecentRun"))),
            opt("runsError", nullable(str())), req("tasks", arr(ref("SchedulerTask")))));
        component("SchedulerRunNow", obj(
            "三种结局：started（带 runId/note）/ skipped（带 reason）/ 未知任务（带 error）",
            opt("status", nullable(str())), opt("runId", nullable(str())),
            opt("note", nullable(str())), opt("reason", nullable(str())),
            opt("error", nullable(str()))));
        component("TaskProgress", obj(
            req("task", str()), req("running", bool()), opt("phase", nullable(str())),
            req("completedSteps", integer()), req("elapsedSeconds", integer("int64")),
            req("startedAt", nullable(str())), req("lastOk", bool()),
            req("lastDurationMs", integer("int64")), req("lastError", nullable(str())),
            req("describe", str())));
        component("TaskProgressAll", obj(req("tasks", mapOf(ref("TaskProgress")))));
        component("ScheduleItem", obj(
            req("id", str()), req("name", str()), req("cron", str()), req("paused", bool()),
            req("prompt", str()), req("nextFireAt", nullable(str())),
            req("lastFiredAt", nullable(str())), req("lastStatus", nullable(str())),
            req("lastError", nullable(str())), req("failureCount", integer()),
            req("autoDisabled", bool())));
        component("ScheduleList", obj(req("schedules", arr(ref("ScheduleItem")))));
        component("ScheduleCreated", obj(req("result", str())));
        component("SchedulePaused", obj(req("paused", bool())));
        component("ScheduleResumed", obj(req("resumed", bool())));
        component("ScheduleCancelled", obj(req("cancelled", bool())));
        component("ScheduleStarted", obj(
            req("scheduleId", str()), req("started", bool()),
            opt("runId", nullable(str())), req("message", str())));
        component("ScheduleRunItem", obj(
            req("id", str()), req("ok", bool()), req("firedAt", str()),
            req("result", str()), req("error", str())));
        component("ScheduleRuns", obj(
            req("scheduleId", str()), req("runs", arr(ref("ScheduleRunItem")))));

        component("DataCollectResult", obj(
            "按分支填字段：单只(code)/全市场(all)/财报(fundamentals)/指数(index)/自选(默认)",
            opt("collected", nullable(integer())), opt("code", nullable(str())),
            opt("scope", nullable(str())), opt("watchlist", nullable(integer())),
            opt("sectors", nullable(integer())), opt("codes", nullable(integer())),
            opt("async", nullable(bool())), opt("note", nullable(str()))));
        component("DataStats", obj(
            req("code", str()), req("bars", integer("int64")), req("indexPath", bool()),
            req("gapTolerance", integer()), req("gapDays", integer()),
            req("gaps", arr(str())), req("storePath", str())));
        component("DataFreshness", obj(
            req("code", str()), req("fresh", bool()), req("latestKLine", str()),
            req("today", str())));
        component("BackfillPhase", obj(
            req("status", str()), req("completed", integer()), req("total", integer()),
            req("errors", arr(str()))));
        component("BackfillWindow", obj(
            "单个 K 线回填窗口；skipped 是窗口内无历史（未上市/停牌），不是失败",
            req("start", str()), req("end", str()), req("status", str()),
            req("completed", integer()), req("total", integer()),
            req("skipped", integer()), req("failed", integer()),
            opt("cursor", nullable(str())), req("errors", arr(str()))));
        component("BackfillProgress", obj(
            req("status", str()), opt("startedAt", nullable(str())),
            opt("completedAt", nullable(str())),
            req("phases", mapOf(ref("BackfillPhase"))),
            opt("running", nullable(bool())),
            opt("floorDate", nullable(str())),
            opt("windowDays", nullable(integer())),
            opt("windows", arr(ref("BackfillWindow"))),
            opt("percent", nullable(integer()))));
        component("BackfillStop", obj(req("status", str())));
        component("ReadinessCoverage", obj(
            req("kline", number()), req("klineEnough120", number()),
            req("fundamentals", number()), req("news", number()),
            req("fundFlow", number())));
        component("ReadinessSummary", obj(
            req("totalStocks", integer()), req("klineHasData", integer()),
            req("klineEnough120", integer()), req("klineEnough20", integer()),
            req("klineFresh", integer()), req("fundHasData", integer()),
            req("fundEnoughYoy", integer()), req("fundEnoughStability", integer()),
            req("newsHasData", integer()), req("newsFresh", integer()),
            req("flowHasData", integer()), req("flowFresh", integer()),
            req("sectorHeatReady", integer()), req("allFiveReady", integer()),
            req("allFiveFresh", integer()),
            req("sectorSnapshots", mapOf(integer())),
            opt("coverage", nullable(ref("ReadinessCoverage")))));
        component("ReadinessGaps", obj(
            req("noKline", arr(str())), req("insufficientBars", arr(str())),
            req("noFundamentals", arr(str())), req("noNews", arr(str())),
            req("noFundFlow", arr(str())),
            req("gapCounts", mapOf(integer()))));
        component("ReadinessReport", obj(
            req("checkDate", date()), req("summary", ref("ReadinessSummary")),
            req("gaps", ref("ReadinessGaps"))));

        // 操作
        op("GET", "/api/scheduler", "系统调度状态（运行标志 + 协调器 + 任务排期）", ps(), null,
            Map.of("200", ref("SchedulerStatus")));
        op("POST", "/api/scheduler/{id}/run", "手动触发一个系统任务",
            ps(ApiParameter.path("id", "任务 id")), null,
            Map.of("200", ref("SchedulerRunNow"), "400", ref("ErrorBody")));
        op("GET", "/api/scheduler/status", "全部系统任务的进度", ps(), null,
            Map.of("200", ref("TaskProgressAll")));
        op("GET", "/api/scheduler/{id}/status", "单个系统任务的进度",
            ps(ApiParameter.path("id", "任务 id")), null,
            Map.of("200", ref("TaskProgress")));

        op("GET", "/api/schedules", "用户定时任务列表", ps(), null,
            Map.of("200", ref("ScheduleList")));
        op("POST", "/api/schedules", "创建用户定时任务", ps(),
            obj(req("name", str()), req("prompt", str()), req("cron", str()),
                opt("condition", nullable(str()))),
            Map.of("200", ref("ScheduleCreated"), "400", ref("ErrorBody")));
        op("POST", "/api/schedules/{id}/pause", "暂停定时任务",
            ps(ApiParameter.path("id", "任务 id")), null,
            Map.of("200", ref("SchedulePaused"), "404", ref("ErrorBody")));
        op("POST", "/api/schedules/{id}/resume", "恢复定时任务",
            ps(ApiParameter.path("id", "任务 id")), null,
            Map.of("200", ref("ScheduleResumed"), "404", ref("ErrorBody")));
        op("POST", "/api/schedules/{id}/run", "手动运行一次定时任务",
            ps(ApiParameter.path("id", "任务 id")), null,
            Map.of("202", ref("ScheduleStarted"), "404", ref("ErrorBody"),
                "409", ref("ScheduleStarted")));
        op("DELETE", "/api/schedules/{id}", "取消定时任务",
            ps(ApiParameter.path("id", "任务 id")), null,
            Map.of("200", ref("ScheduleCancelled"), "404", ref("ErrorBody")));
        op("GET", "/api/schedules/{id}/runs", "定时任务运行历史",
            ps(ApiParameter.path("id", "任务 id")), null,
            Map.of("200", ref("ScheduleRuns")));

        op("POST", "/api/data/collect", "触发数据采集（单只/全市场/财报/指数/自选）",
            ps(ApiParameter.query("code", str(), false, "单只代码"),
               ApiParameter.query("scope", enumOf(List.of("all", "fundamentals", "index")),
                   false, "采集范围（缺省 = 自选）")), null,
            Map.of("200", ref("DataCollectResult"), "202", ref("DataCollectResult")));
        op("GET", "/api/data/stats", "K 线覆盖与缺口",
            ps(ApiParameter.query("code", str(), false, "股票代码，默认 600519"),
               ApiParameter.query("gapTolerance", integer(), false, "缺口容忍天数，默认 5")),
            null, Map.of("200", ref("DataStats")));
        op("GET", "/api/data/freshness", "某只票的 K 线新鲜度",
            ps(ApiParameter.query("code", str(), false, "股票代码，默认 600519")), null,
            Map.of("200", ref("DataFreshness")));
        op("GET", "/api/data/readiness", "全市场五类数据就绪度（覆盖 + 缺口）", ps(), null,
            Map.of("200", ref("ReadinessReport")));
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
