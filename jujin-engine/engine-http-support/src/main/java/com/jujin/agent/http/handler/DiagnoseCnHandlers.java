package com.jujin.agent.http.handler;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.assess.core.DiagnosisEvent;

import com.jujin.agent.assess.core.InvestStyle;

import com.jujin.agent.assess.core.DiagnosisFreshness;

import com.jujin.agent.assess.assembly.PipelineAssembly;

import com.jujin.agent.assess.engine.DiagnosisEngine;

import com.jujin.agent.assess.core.DiagnosisResult;

import com.jujin.agent.assess.store.NodeDetailStore;

import com.jujin.agent.assess.render.ReportGenerator;

import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;

import com.jujin.agent.assess.store.DiagnosisStorePort;

import com.jujin.agent.storage.Market;
import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.agent.http.support.ApiSupport;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static com.jujin.agent.http.support.ApiSupport.badRequest;
import static com.jujin.agent.http.support.ApiSupport.abortingListener;
import static com.jujin.agent.http.support.ApiSupport.intParam;
import static com.jujin.agent.http.support.ApiSupport.investStyleParam;
import static com.jujin.agent.http.support.ApiSupport.isClientGone;
import static com.jujin.agent.http.support.ApiSupport.notFound;
import static com.jujin.agent.http.support.ApiSupport.pathVar;
import static com.jujin.agent.http.support.ApiSupport.queryParam;
import com.jujin.agent.http.support.AnalysisSerialization;
import static com.jujin.agent.http.support.AnalysisSerialization.Serialize.eventMap;

/**
 * CN diagnosis routes.
 *
 * <p>市场不在这里做参数合并：CN 的路由是 {@code /api/analysis/{code}}，US/HK 是
 * {@code /api/us/analysis/{ticker}} / {@code /api/hk/analysis/{code}}，路径变量与
 * 现有客户端契约不同；US/HK 由 {@code AnalysisMarketHandlers} 单独承载。因此本类
 * 按市场命名，避免把只服务 CN 的 handler 说成通用诊断入口。
 */
public final class DiagnoseCnHandlers {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnoseCnHandlers.class);

    private DiagnoseCnHandlers() {}

    /** 诊股完成后落盘完整 HTML 报告到 {@code outputs/reports/}，文件名带时间戳。
     *  styleId 随档案进入报告（策略卡与决策口径标注）。 */
    static Optional<Path> persistReport(DiagnosisResult result, String code, Market market, String styleId) {
        try {
            Path file = reportDir().resolve(reportName(market, code));
            Files.writeString(file, ReportGenerator.toHtml(result,
                com.jujin.agent.assess.core.InvestStyle.of(styleId), market));
            LOG.info("诊股报告已保存: {}", file);
            return Optional.of(file);
        } catch (Exception e) {
            LOG.warn("保存诊股报告失败 code={}", code, e);
            return Optional.empty();
        }
    }

    /** 该股票最近一次已落盘的 HTML 报告（{@link #persistReport} 的读取面）。 */
    static Optional<Path> latestReport(String code, Market market) {
        String prefix = market + "_" + code + "_";
        try (var files = Files.list(reportDir())) {
            return files.filter(f -> {
                    String n = f.getFileName().toString();
                    return n.startsWith(prefix) && n.endsWith(".html");
                })
                .max(java.util.Comparator.comparing(DiagnoseCnHandlers::mtime));
        } catch (Exception e) {
            return Optional.empty(); // 目录不存在 = 从未落盘
        }
    }

    private static java.nio.file.attribute.FileTime mtime(Path f) {
        try { return Files.getLastModifiedTime(f); }
        catch (java.io.IOException e) { return java.nio.file.attribute.FileTime.fromMillis(0); }
    }

    private static Path reportDir() throws java.io.IOException {
        Path dir = StoragePaths.home().resolve(StoragePaths.OUTPUTS_REPORTS);
        Files.createDirectories(dir);
        return dir;
    }

    private static String reportName(Market market, String code) {
        String ts = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").format(MarketTime.now());
        return market + "_" + code + "_" + ts + ".html";
    }

    /** 缓存命中时构造 SSE result 事件（键与正常诊断的 result 事件对齐，前端 mapResult 可解析）。 */
    static Map<String, Object> cacheResultEvent(Map<String, Object> cached) {        var m = new LinkedHashMap<String, Object>();
        m.put("node", "pm");
        m.put("status", "result");
        m.put("label", "完成");
        m.put("progress", 100);
        m.put("message", "");
        var extra = new LinkedHashMap<String, Object>();
        extra.put("ticker", cached.getOrDefault("code", ""));
        extra.put("tickerName", cached.getOrDefault("name", ""));
        extra.put("date", cached.getOrDefault("date", ""));
        extra.put("decision", cached.getOrDefault("decision", "HOLD"));
        extra.put("confidence", cached.getOrDefault("confidence", 0));
        extra.put("calibratedConfidence",
            cached.getOrDefault("calibratedConfidence", cached.getOrDefault("confidence", 0)));
        extra.put("calibrationApplied", cached.getOrDefault("calibrationApplied", false));
        extra.put("calibrationSamples", cached.getOrDefault("calibrationSamples", 0));
        extra.put("position", cached.getOrDefault("position", 0));
        extra.put("reasoning", cached.getOrDefault("reasoning", ""));
        Object ar = cached.get("analystReports");
        extra.put("analystReportsJson", ar != null ? ar : "[]");
        extra.put("debateSummary", cached.getOrDefault("debateSummary", ""));
        extra.put("investmentPlan", cached.getOrDefault("investmentPlan", ""));
        extra.put("tradingPlan", cached.getOrDefault("tradingPlan", ""));
        extra.put("riskDebateSummary", cached.getOrDefault("riskDebateSummary", ""));
        extra.put("risk", cached.getOrDefault("risk", ""));
        extra.put("exitPlan", cached.getOrDefault("exitPlan", ""));
        extra.put("stockholdersPlan", cached.getOrDefault("stockholdersPlan", ""));
        m.put("extra", extra);
        return m;
    }

    /** 缓存完整性校验：旧 schema 缓存（缺分析师/计划/辩论）或关键节点失败残留
     *  （无决策理由的默认 HOLD 半成品）视为未命中，重新诊断。 */
    static boolean isCompleteCache(Map<String, Object> cached) {
        Object ar = cached.get("analystReports");
        if (ar == null || ar.toString().isBlank() || "[]".equals(ar.toString())) return false;
        Object plan = cached.get("investmentPlan");
        Object trade = cached.get("tradingPlan");
        if (plan == null || plan.toString().isBlank()) return false;
        if (trade == null || trade.toString().isBlank()) return false;
        // PM 失败兜底产生的半成品：decision/reasoning 为空（ResultAssembler 默认值）
        Object decision = cached.get("decision");
        Object reasoning = cached.get("reasoning");
        if (decision == null || decision.toString().isBlank()) return false;
        if (reasoning == null || reasoning.toString().isBlank()) return false;
        return true;
    }

    public static final class Diagnose implements RouteHandler {
        private final DiagnosisEngine graph;
        private final PipelineAssembly assembly;
        private final DiagnosisStorePort store;
        private final DiagnosisFreshness freshness;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public Diagnose(@Inject DiagnosisEngine graph, @Inject PipelineAssembly assembly,
                        @Inject DiagnosisStorePort store,
                        @Inject DiagnosisFreshness freshness,
                        @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.graph = graph; this.assembly = assembly; this.store = store;
            this.freshness = freshness;
            this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            // mode 白名单收口：管线只有 light/full 两档；未知值归一为 full，
            // 防止自由文本流入缓存指纹/缓存文件名（旧实现 mode=medium 永远不命中缓存，每次全量重跑）。
            String mode = "light".equals(queryParam(ctx, "mode")) ? "light" : "full";
            String code = AnalysisSerialization.Serialize.decode(pathVar(ctx, "code"));
            String investStyle = investStyleParam(queryParam(ctx, "investStyle"));
            InvestStyle style = InvestStyle.of(investStyle);

            // Check cache
            assembly.ensureReady();
            String dagJson = assembly.getDagJson();
            if (dagJson != null) {
                Optional<String> fp = freshness.fingerprint(requestAccounts.id(), code, Market.CN, style, dagJson,
                    assembly.debateRounds(), assembly.riskRounds(), mode);
                if (fp.isPresent()) {
                    Optional<Map<String, Object>> cached = store.findCached(requestAccounts.id(), code, Market.CN, investStyle, fp.get());
                    if (cached.isPresent() && isCompleteCache(cached.get())) {
                        ctx.sendJson(200, cached.get());
                        return;
                    }
                }
            }

            var result = "light".equals(mode) ? graph.diagnoseLight(requestAccounts.id(), code, Market.CN, null, investStyle)
                : graph.diagnose(requestAccounts.id(), code, Market.CN, null, investStyle);
            Optional<String> fp = freshness.fingerprint(requestAccounts.id(), code, Market.CN, style,
                assembly.getDagJson(), assembly.debateRounds(), assembly.riskRounds(), mode);
            store.save(requestAccounts.id(), result, Market.CN, investStyle, fp.orElse(null));
            persistReport(result, code, Market.CN, investStyle);
            ctx.sendJson(200, result);
        }

    }

    public static final class DiagnoseStream implements RouteHandler {
        private final DiagnosisEngine graph;
        private final PipelineAssembly assembly;
        private final DiagnosisStorePort store;
        private final DiagnosisFreshness freshness;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        private final com.jujin.agent.assess.agent.AgentDiagnosis agentDiagnosis;
        /** PM 的额外工具面（联网检索/抓网页）—— 给不给由装配层决定，agent 自己不筛。 */
        private final com.jujin.agent.abilities.web.WebAbility webAbility;
        private final NodeDetailStore nodeDetails;
        public DiagnoseStream(@Inject DiagnosisEngine graph, @Inject PipelineAssembly assembly,
                              @Inject DiagnosisStorePort store,
                              @Inject DiagnosisFreshness freshness,
                              @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts,
                              @Inject com.jujin.agent.assess.agent.AgentDiagnosis agentDiagnosis,
                              @Inject com.jujin.agent.abilities.web.WebAbility webAbility,
                              @Inject NodeDetailStore nodeDetails) {
            this.graph = graph; this.assembly = assembly; this.store = store;
            this.freshness = freshness;
            this.requestAccounts = requestAccounts;
            this.agentDiagnosis = agentDiagnosis;
            this.webAbility = webAbility;
            this.nodeDetails = nodeDetails;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            // mode 白名单收口：管线有 light/full 两档，外加 agent（PM 自己找节点问）。
            // 未知值归一为 full，防止自由文本流入缓存指纹/缓存文件名
            // （旧实现 mode=medium 永远不命中缓存，每次全量重跑）。
            String rawMode = queryParam(ctx, "mode");
            String mode = switch (rawMode == null ? "" : rawMode) {
                case "light" -> "light";
                case "agent" -> "agent";
                default -> "full";
            };
            String investStyle = investStyleParam(queryParam(ctx, "investStyle"));
            String code = AnalysisSerialization.Serialize.decode(pathVar(ctx, "code"));
            // 请求"到没到服务端"必须可判：排查"整个请求没下文"时，这一行是第一条证据
            // （2026-11-11 那次误判就卡在这里 —— 分不清是浏览器没发、还是服务端没接）。
            LOG.info("SSE 诊断请求到达 CN {} mode={} style={}", code, mode, investStyle);

            // ── agent 模式：没有固定图，也就没有缓存重放/指纹一说 ──
            // 过程不可复现（模型自己决定问谁），命中缓存等于把上一次的探索当成这一次的结论，
            // 所以**不查缓存、也不写缓存**；结果同样不落 DiagnosisStore（历史/测评口径不被污染）。
            if ("agent".equals(mode)) {
                // 工具闭包要的账户/市场上下文；web 工具不报进度，事件出口用 NOOP。
                var webCtx = new com.jujin.agent.runtime.tool.AbilityContext(
                    requestAccounts.id(), requestAccounts.id(), "CN",
                    com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP, () -> false);
                try (SseEmitter emitter = ctx.sse()) {
                    DiagnosisEvent.Listener listener = abortingListener(emitter,
                        event -> JsonUtils.toJson(AnalysisSerialization.Serialize.eventMap(event)));
                    DiagnosisResult result;
                    try {
                        result = agentDiagnosis.diagnose(requestAccounts.id(), code, Market.CN,
                            listener, investStyle,
                            (registry, ledger) -> registry.registerAll(
                                webAbility.toolsFor(webCtx, ledger)));   // 三工具带 run 级账本
                    } catch (RuntimeException e) {
                        if (isClientGone(e)) {
                            LOG.debug("client disconnected, agent diagnosis aborted for {}", code);
                            return;
                        }
                        throw e;
                    }
                    emitter.send(JsonUtils.toJson(AnalysisSerialization.Serialize.eventMap(
                        DiagnosisEvent.result(result))));
                }
                return;
            }

            // ── Check for cached same-day result (before opening SSE) ──
            assembly.ensureReady();
            InvestStyle style = InvestStyle.of(investStyle);
            String dagJson = assembly.getDagJson();
            if (dagJson != null) {
                Optional<String> fp = freshness.fingerprint(requestAccounts.id(), code, Market.CN, style, dagJson,
                    assembly.debateRounds(), assembly.riskRounds(), mode);
                if (fp.isPresent()) {
                    Optional<Map<String, Object>> cached = store.findCached(requestAccounts.id(),
                        code, Market.CN, investStyle, fp.get());
                    if (cached.isPresent() && isCompleteCache(cached.get())
                            && nodeDetails.exists(requestAccounts.id(), code, Market.CN, investStyle, mode, MarketTime.today())) {
                        // 缓存命中：重放全部节点事件（start→done），再发 result，
                        // 前端看到完整诊断过程与内容
                        try (SseEmitter emitter = ctx.sse()) {
                            var nodes = nodeDetails.load(requestAccounts.id(), code, Market.CN, investStyle, mode, MarketTime.today());
                            if (nodes != null) {
                                for (var e : nodes.entrySet()) {
                                    var d = e.getValue();
                                    emitter.send(JsonUtils.toJson(Map.of(
                                        "node", e.getKey(), "status", "start", "label", d.label(),
                                        "progress", d.progress(), "message", "")));
                                    emitter.send(JsonUtils.toJson(Map.of(
                                        "node", e.getKey(), "status", "done", "label", d.label(),
                                        "progress", d.progress(), "message", "",
                                        "extra", Map.of("sentiment", d.sentiment(), "summary", d.summary()))));
                                }
                            }
                            emitter.send(JsonUtils.toJson(cacheResultEvent(cached.get())));
                        }
                        return;
                    }
                    if (cached.isPresent()) {
                        LOG.warn("Cache incomplete for {} (old schema), re-running diagnosis", code);
                    }
                }
            }

            try (SseEmitter emitter = ctx.sse()) {
                // ── Full diagnosis with SSE streaming ──
                // Keep-alive 由框架 SseEmitter 自带（15s `: ping`）— 自建心跳 executor
                // 冗余且异常路径不 shutdown（历史缺陷），已移除。
                // SseEmitter.send() 已有内置 synchronized(this)，外层锁会阻塞
                // 心跳线程（15s : ping），导致代理/CDN 空闲超时断开连接。
                // 断线感知：客户端走后抛 ClientDisconnectedException 中止整图，不再烧 LLM；
                // 非 IO 异常沿旧行为吞掉保整图（见 ApiSupport.abortingListener）
                DiagnosisEvent.Listener listener = abortingListener(emitter,
                    event -> JsonUtils.toJson(AnalysisSerialization.Serialize.eventMap(event)));
                DiagnosisResult result;
                try {
                    if ("light".equals(mode)) {
                        result = graph.diagnoseLight(requestAccounts.id(), code, Market.CN, listener, investStyle);
                    }
                    else result = graph.diagnose(requestAccounts.id(), code, Market.CN, listener, investStyle);
                } catch (RuntimeException e) {
                    if (isClientGone(e)) {
                        LOG.debug("client disconnected, diagnosis aborted for {}", code);
                        return;
                    }
                    throw e;
                }
                // Save with fingerprint for future cache hits
                Optional<String> fp = freshness.fingerprint(requestAccounts.id(), code, Market.CN, style,
                    assembly.getDagJson(), assembly.debateRounds(), assembly.riskRounds(), mode);
                store.save(requestAccounts.id(), result, Market.CN, investStyle, fp.orElse(null));
                persistReport(result, code, Market.CN, investStyle);
            }
        }
    }

    /**
     * 获取最新诊断报告（当日）
     * GET /api/analysis/{code}/latest?style=value
     */
    public static final class GetLatestDiagnosis implements RouteHandler {
        private final DiagnosisStorePort diagnosisStore;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        public GetLatestDiagnosis(@Inject DiagnosisStorePort diagnosisStore,
                                  @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.diagnosisStore = diagnosisStore; this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String code = AnalysisSerialization.Serialize.decode(pathVar(ctx, "code"));
            String style = queryParam(ctx, "style", "value");

            Optional<Map<String, Object>> diagnosis =
                diagnosisStore.loadLatest(requestAccounts.id(), code, Market.CN, style);

            if (diagnosis.isEmpty()) {
                throw notFound("未找到诊断报告: " + code + " (" + style + ")");
            }

            ctx.sendJson(200, diagnosis.get());
        }
    }

    /**
     * 查询历史诊断记录
     * GET /api/analysis/{code}/history?style=value&amp;limit=10
     */
    public static final class GetDiagnosisHistory implements RouteHandler {
        private final DiagnosisStorePort diagnosisStore;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        public GetDiagnosisHistory(@Inject DiagnosisStorePort diagnosisStore,
                                  @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.diagnosisStore = diagnosisStore; this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String code = AnalysisSerialization.Serialize.decode(pathVar(ctx, "code"));
            String style = queryParam(ctx, "style", "value");
            int limit = intParam(ctx, "limit", 10);

            List<Map<String, Object>> history =
                diagnosisStore.loadRecent(requestAccounts.id(), code, Market.CN, style, limit);

            ctx.sendJson(200, new com.jujin.agent.http.dto.AnalysisViews.HistoryDetail(
                code, style, history.size(),
                history.stream().map(com.jujin.agent.http.dto.AnalysisViews::historyRow).toList()));
        }
    }

    /**
     * 批量查询诊断状态
     * POST /api/analysis/batch/status
     * Body: {"codes": ["600519", "000858"], "style": "value"}
     */
    public static final class BatchDiagnosisStatus implements RouteHandler {
        private final DiagnosisStorePort diagnosisStore;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        public BatchDiagnosisStatus(@Inject DiagnosisStorePort diagnosisStore,
                                  @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.diagnosisStore = diagnosisStore; this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) {
                throw badRequest("需要请求体: {\"codes\": [...]}");
            }
            @SuppressWarnings("unchecked")
            List<String> codes = body.get("codes") instanceof List<?> l
                ? (List<String>) l : null;
            if (codes == null || codes.isEmpty()) {
                throw badRequest("缺少 codes: {\"codes\": [...]}");
            }
            String style = (String) body.getOrDefault("style", "value");

            Map<String, Boolean> status = new LinkedHashMap<>();
            for (String code : codes) {
                boolean exists = diagnosisStore.existsToday(requestAccounts.id(), code, Market.CN, style);
                status.put(code, exists);
            }

            ctx.sendJson(200, new com.jujin.agent.http.dto.AnalysisViews.BatchStatus(style, status));
        }
    }

    /**
     * GET /api/analysis/{code}/report — 直接返回该股票最近一次落盘的独立 HTML
     * （text/html，可在新标签页打开/另存）。从未诊断过时现算一次并落盘 —
     * 旧实现每次都全量重跑诊断（烧 token 且从不读已保存的报告）。
     */
    public static final class Report implements RouteHandler {
        private final DiagnosisEngine graph;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public Report(@Inject DiagnosisEngine graph,
                      @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.graph = graph; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = AnalysisSerialization.Serialize.decode(pathVar(ctx, "code"));
            var file = latestReport(code, Market.CN);
            if (file.isEmpty()) {
                String style = queryParam(ctx, "investStyle");
                if (style == null || style.isBlank()) style = "value";
                file = persistReport(graph.diagnose(requestAccounts.id(), code, Market.CN, null, style), code, Market.CN, style);
            }
            if (file.isEmpty()) {
                ctx.sendJson(500, Map.of("error", "报告生成失败",
                    "code", "REPORT_GENERATION_FAILED"));
                return;
            }
            ctx.setHeader("Content-Type", "text/html; charset=utf-8");
            ctx.sendText(200, Files.readString(file.get()));
        }
    }

    /** Trend analysis — GET /api/analysis/{code}/trend */
    public static final class Trend implements RouteHandler {
        private final DiagnosisEngine graph;
        private final DiagnosisMemories memories;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public Trend(@Inject DiagnosisEngine graph, @Inject DiagnosisMemories memories,
                     @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.graph = graph; this.memories = memories; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = AnalysisSerialization.Serialize.decode(pathVar(ctx, "code"));
            Market market = Market.detect(code);
            String investStyle = queryParam(ctx, "investStyle");
            var result = graph.diagnose(requestAccounts.id(), code, market, null, investStyle);
            String prevCtx = memories.forAccount(requestAccounts.id()).getPastContextForPrompt(code);
            boolean hasPrev = !prevCtx.isBlank();
            String trend = "首次诊股";
            if (hasPrev) {
                var prevDec = prevCtx.contains("BUY") || prevCtx.contains("OVERWEIGHT") ? "bullish"
                    : prevCtx.contains("SELL") || prevCtx.contains("UNDERWEIGHT") ? "bearish" : "neutral";
                var curDec = result.decision() == DiagnosisResult.Decision.BUY
                    || result.decision() == DiagnosisResult.Decision.OVERWEIGHT ? "bullish"
                    : result.decision() == DiagnosisResult.Decision.SELL
                    || result.decision() == DiagnosisResult.Decision.UNDERWEIGHT ? "bearish" : "neutral";
                trend = prevDec.equals(curDec) ? "维持" + prevDec : prevDec + "→" + curDec;
            }
            ctx.sendJson(200, Map.of("code", code, "decision", result.decision().name(),
                "confidence", result.confidence(),
                "calibratedConfidence", result.calibratedConfidence(),
                "calibrationApplied", result.calibrationApplied(),
                "calibrationSamples", result.calibrationSamples(),
                "position", result.position(),
                "trend", trend, "hasPrevious", hasPrev));
        }
    }
}
