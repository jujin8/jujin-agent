package com.jujin.agent.analyst;

import com.jujin.agent.analyst.DiagnosisResult.AnalystReport;
import com.jujin.agent.analyst.DiagnosisResult.Decision;
import com.jujin.agent.analyst.analyst.*;
import com.jujin.agent.data.*;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.store.LocalDataStore;
import com.jujin.freeway.flow.*;
import com.jujin.freeway.ioc.EventBus;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;

/**
 * Multi-market stock diagnosis as a freeway-flow DAG.
 *
 * <pre>
 * Collect → fork(PARALLEL) 7 analysts → join(PARALLEL) → QualityGate → Manager
 *   → Bull0 → Bear0 → Bull1 → Bear1 → Bull2 → Bear2  (3 rounds)
 *   → [DebateNeutral]  (configurable, evaluates debate quality)
 *   → Plan → Trader
 *   → riskAgg0 → riskCon0 → riskNeu0 → riskAgg1 → riskCon1 → riskNeu1  (N rounds)
 *   → PM(position + decision)
 * </pre>
 */
public final class AnalyseGraph implements DiagnosisEngine {

    private static final Logger LOG = LoggerFactory.getLogger(AnalyseGraph.class);
    private final LlmClient deepLlm;
    private final LlmClient thinkingLlm;
    private final InvestStyleProfile investStyle;
    private final DiagnosisMemory memory;
    private final KlineStore klineRepo;
    private final EventBus eventBus;
    private final GraphSetup graphSetup;
    @Inject private LlmClient fastLlm;
    @Inject private LocalDataStore store;
    @Inject private DataService dataService;
    @Inject private FlowEngine engine;
    @Inject private ReflectionEngine reflectionEngine;
    private final ResultAssembler resultAssembler;

    public AnalyseGraph(@Inject("deep") LlmClient deepLlm,
                        @Inject("thinking") LlmClient thinkingLlm,
                        @Inject DiagnosisMemory memory,
                        @Inject KlineStore klineRepo,
                        @Inject EventBus eventBus,
                        @Inject GraphSetup graphSetup,
                        @Value("${AGENT_INVEST_STYLE:value}") String styleId) {
        this.deepLlm = deepLlm;
        this.thinkingLlm = thinkingLlm;
        this.memory = memory;
        this.klineRepo = klineRepo;
        this.eventBus = eventBus;
        this.graphSetup = graphSetup;
        this.resultAssembler = new ResultAssembler(graphSetup.debateRounds(), graphSetup.riskRounds());
        this.investStyle = InvestStyleProfile.of(styleId);
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase B: deferred reflection on prior decisions
    // ═══════════════════════════════════════════════════════════════

    /**
     * Resolve a pending decision — delegated to {@link ReflectionEngine}.
     * Public for manual reflection API (called from handler).
     */
    public void resolvePending(String code, Market market, DiagnosisMemory.PastEntry pending) {
        reflectionEngine.resolvePending(code, market, pending);
    }

    /** Resolve pending with explicit investStyle — delegated to {@link ReflectionEngine}. */
    public void resolvePending(String code, Market market, DiagnosisMemory.PastEntry pending,
                               String investStyle) {
        reflectionEngine.resolvePending(code, market, pending, investStyle);
    }

    /** Resolve all pending memory entries — delegated to {@link ReflectionEngine}. */
    public void resolveAllPending() {
        reflectionEngine.resolveAllPending();
    }

    public DiagnosisResult diagnose(String ticker) { return diagnose(ticker, Market.CN, null); }

    // ── StockIdentity 重载（Phase 5） ──────────────────────

    /** 使用 StockIdentity 运行诊断（简写 — CN 市场默认）。 */
    public DiagnosisResult diagnose(StockIdentity stock) {
        return diagnose(stock.code(), stock.market(), null);
    }

    /** 使用 StockIdentity 运行诊断并指定投资风格。 */
    public DiagnosisResult diagnose(StockIdentity stock, DiagnosisEvent.Listener listener,
                                     String investStyleOverride) {
        return diagnose(stock.code(), stock.market(), listener, investStyleOverride);
    }

    /** Lightweight diagnosis with StockIdentity. */
    public DiagnosisResult diagnoseLight(StockIdentity stock, DiagnosisEvent.Listener listener) {
        return diagnoseLight(stock.code(), stock.market(), listener);
    }

    /** Lightweight diagnosis: analysts + Manager + PM. */
    public DiagnosisResult diagnoseLight(String ticker, Market market) {
        return diagnoseLight(ticker, market, null);
    }

    /**
     * Lightweight diagnosis with SSE listener.
     */
    public DiagnosisResult diagnoseLight(String ticker, Market market,
                                         DiagnosisEvent.Listener listener, String investStyleOverride) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting LIGHT diagnosis for {} ({})", ticker, code);
        return runGraph(code, market, graphSetup.getGraph(), "light", listener, investStyleOverride);
    }

    public DiagnosisResult diagnoseLight(String ticker, Market market,
                                         DiagnosisEvent.Listener listener) {
        return diagnoseLight(ticker, market, listener, null);
    }

    /** Common graph execution + result building. */
    private DiagnosisResult runGraph(String code, Market market, Graph graph, String mode) {
        return runGraph(code, market, graph, mode, null);
    }


    // ── DAG setup delegated to GraphSetup ───────────────────────

    public String getDagJson()  { return graphSetup.getDagJson(); }
    public int debateRounds()   { return graphSetup.debateRounds(); }
    public int riskRounds()     { return graphSetup.riskRounds(); }
    public Graph getGraph()     { return graphSetup.getGraph(); }

    // mode: "light" | "full"
    public DiagnosisResult diagnose(String ticker, Market market) {
        return diagnose(ticker, market, null);
    }

    /** Run diagnosis as-of a historical date (for backtest). */
    public DiagnosisResult diagnoseWithDate(String ticker, Market market, LocalDate backtestDate) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting backtest diagnosis for {} ({}) as-of {}", ticker, code, backtestDate);
        graphSetup.ensureReady();
        FlowContext ctx = FlowContext.of();
        ctx.put(KEY.CODE, code); ctx.put(KEY.MARKET, market); ctx.put(KEY.MODE, "full");
        ctx.put(KEY.BACKTEST_DATE, backtestDate);
        ctx.put(KEY.INVEST_STYLE_CTX, investStyle.toContext());
        ctx.put(KEY.INVEST_STYLE_ID, investStyle.id());
        engine.eval(graphSetup.getGraph(), ctx);
        DiagnosisCheckpoint.clear(code, market);
        return resultAssembler.build(code, ctx, "full");
    }

    private DiagnosisResult runGraph(String code, Market market, Graph graph, String mode,
                                     DiagnosisEvent.Listener listener) {
        return runGraph(code, market, graph, mode, listener, null);
    }

    private DiagnosisResult runGraph(String code, Market market, Graph graph, String mode,
                                     DiagnosisEvent.Listener listener, String investStyleOverride) {
        long t0 = System.currentTimeMillis();

        // Set diagnostic context for structured logging across all DAG nodes
        DiagnosticContext.set(code, market.name());
        try {
            graphSetup.ensureReady();
            FlowContext ctx = FlowContext.of();
            ctx.put(KEY.CODE, code); ctx.put(KEY.MARKET, market); ctx.put(KEY.MODE, mode);
            if (listener != null) ctx.put(KEY.LISTENER, listener);
            InvestStyleProfile activeStyle = investStyleOverride != null && !investStyleOverride.isBlank()
                ? InvestStyleProfile.of(investStyleOverride) : investStyle;
            ctx.put(KEY.INVEST_STYLE_CTX, activeStyle.toContext());
            ctx.put(KEY.INVEST_STYLE_ID, activeStyle.id());

            if (eventBus != null)
                eventBus.publish(new AgentEvent.DiagnosisStarted(code, market.name()));

            if (eventBus != null)
                eventBus.publish(new MetricEvent.DiagnosisStarted(code, market.name(), mode));

            if (memory != null) memory.getPending(code).ifPresent(pending -> {
                try {
                    resolvePending(code, market, pending, pending.investStyle());
                } catch (Exception e) {
                    LOG.warn("Reflection resolve failed for {}: {}", code, e.getMessage());
                }
            });

            try {
                engine.eval(graph, ctx);
            } catch (Exception e) {
                long durationMs = System.currentTimeMillis() - t0;
                LOG.error("Diagnosis failed for {} after {} ms", code, durationMs, e);
                if (eventBus != null) {
                    eventBus.publish(new AgentEvent.DiagnosisFailed(code, e.getMessage()));
                    eventBus.publish(new MetricEvent.DiagnosisFailure(code, market.name(), e.getMessage()));
                }
                throw e;
            }
            var result = resultAssembler.build(code, ctx, mode);
            if (listener != null) listener.onEvent(DiagnosisEvent.result(result));
            if (memory != null && result != null) memory.markPending(code, activeStyle.id(), market, result);

            long durationMs = System.currentTimeMillis() - t0;
            if (eventBus != null && result != null) {
                eventBus.publish(new AgentEvent.DiagnosisDone(code, market.name(),
                        result.decision().name(),
                        result.confidence() != null ? result.confidence().intValue() : 0,
                        result.position() != null ? result.position().intValue() : 0));
                eventBus.publish(new MetricEvent.DiagnosisSuccess(code, market.name(), durationMs));
            }
            LOG.info("Diagnosis complete for {}: decision={} confidence={} position={}% elapsed={}ms",
                    code, result.decision(), result.confidence(), result.position(), durationMs);
            return result;
        } finally {
            // Always clear diagnostic context to avoid leaking to thread pool
            DiagnosticContext.clear();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase 2: Trader
    // ═══════════════════════════════════════════════════════════════

    public DiagnosisResult diagnose(String ticker, Market market,
                                     DiagnosisEvent.Listener listener) {
        return diagnose(ticker, market, listener, null);
    }

    public DiagnosisResult diagnose(String ticker, Market market,
                                     DiagnosisEvent.Listener listener,
                                     String investStyleOverride) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting diagnosis for {} ({}) style={}", ticker, code, investStyleOverride != null ? investStyleOverride : investStyle.id());
        return runGraph(code, market, graphSetup.getGraph(), "full", listener, investStyleOverride);
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase 3: Three-way Risk Debate (cycling)
    // ═══════════════════════════════════════════════════════════════

    // ═══════════════════════════════════════════════════════════════
    // Result assembly
    // ═══════════════════════════════════════════════════════════════

    // ── Helpers ───────────────────────────────────────────────────

    // ── Plan / Trader / PM prompts ─────────────────────────


    // ═══════════════════════════════════════════════════════════════
    // Collect / Quality Gate Done
    // ═══════════════════════════════════════════════════════════════
}
