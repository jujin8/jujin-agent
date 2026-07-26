package com.jujin.agent.analyst;

import com.jujin.agent.data.*;
import com.jujin.freeway.flow.*;
import com.jujin.freeway.ioc.EventBus;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;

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
    private final InvestStyleProfile investStyle;
    private final DiagnosisMemory memory;
    private final EventBus eventBus;
    private final GraphSetup graphSetup;
    private final ResultAssembler resultAssembler;
    @Inject private FlowEngine engine;
    @Inject private ReflectionEngine reflectionEngine;

    public AnalyseGraph(@Inject DiagnosisMemory memory,
                        @Inject EventBus eventBus,
                        @Inject GraphSetup graphSetup,
                        @Value("${AGENT_INVEST_STYLE:value}") String styleId) {
        this.memory = memory;
        this.eventBus = eventBus;
        this.graphSetup = graphSetup;
        this.resultAssembler = new ResultAssembler(graphSetup.debateRounds(), graphSetup.riskRounds());
        this.investStyle = InvestStyleProfile.of(styleId);
    }

    // ═══════════════════════════════════════════════════════════════
    // DiagnosisEngine interface
    // ═══════════════════════════════════════════════════════════════

    public DiagnosisResult diagnose(String ticker) { return diagnose(ticker, Market.CN, null); }

    public DiagnosisResult diagnose(String ticker, Market market) {
        return diagnose(ticker, market, null);
    }

    public DiagnosisResult diagnose(String ticker, Market market,
                                     DiagnosisEvent.Listener listener) {
        return diagnose(ticker, market, listener, null);
    }

    public DiagnosisResult diagnose(String ticker, Market market,
                                     DiagnosisEvent.Listener listener,
                                     String investStyleOverride) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting diagnosis for {} ({}) style={}", ticker, code,
            investStyleOverride != null ? investStyleOverride : investStyle.id());
        return runGraph(code, market, "full", listener, investStyleOverride);
    }

    public DiagnosisResult diagnose(StockIdentity stock) {
        return diagnose(stock.code(), stock.market(), null);
    }

    public DiagnosisResult diagnose(StockIdentity stock, DiagnosisEvent.Listener listener,
                                     String investStyleOverride) {
        return diagnose(stock.code(), stock.market(), listener, investStyleOverride);
    }

    public DiagnosisResult diagnoseLight(String ticker, Market market) {
        return diagnoseLight(ticker, market, null);
    }

    public DiagnosisResult diagnoseLight(String ticker, Market market,
                                         DiagnosisEvent.Listener listener) {
        return diagnoseLight(ticker, market, listener, null);
    }

    public DiagnosisResult diagnoseLight(String ticker, Market market,
                                         DiagnosisEvent.Listener listener, String investStyleOverride) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting LIGHT diagnosis for {} ({})", ticker, code);
        return runGraph(code, market, "light", listener, investStyleOverride);
    }

    public DiagnosisResult diagnoseLight(StockIdentity stock, DiagnosisEvent.Listener listener) {
        return diagnoseLight(stock.code(), stock.market(), listener);
    }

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

    // ═══════════════════════════════════════════════════════════════
    // Reflection (DiagnosisEngine interface)
    // ═══════════════════════════════════════════════════════════════

    public void resolvePending(String code, Market market, DiagnosisMemory.PastEntry pending) {
        reflectionEngine.resolvePending(code, market, pending);
    }

    public void resolvePending(String code, Market market, DiagnosisMemory.PastEntry pending,
                               String investStyle) {
        reflectionEngine.resolvePending(code, market, pending, investStyle);
    }

    public void resolveAllPending() {
        reflectionEngine.resolveAllPending();
    }

    // ═══════════════════════════════════════════════════════════════
    // Private: graph execution
    // ═══════════════════════════════════════════════════════════════

    private DiagnosisResult runGraph(String code, Market market, String mode,
                                     DiagnosisEvent.Listener listener, String investStyleOverride) {
        long t0 = System.currentTimeMillis();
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

            if (eventBus != null) eventBus.publish(new AgentEvent.DiagnosisStarted(code, market.name()));
            if (eventBus != null) eventBus.publish(new MetricEvent.DiagnosisStarted(code, market.name(), mode));

            if (memory != null) memory.getPending(code).ifPresent(pending -> {
                try {
                    resolvePending(code, market, pending, pending.investStyle());
                } catch (Exception e) {
                    LOG.warn("Reflection resolve failed for {}: {}", code, e.getMessage());
                }
            });

            try {
                engine.eval(graphSetup.getGraph(), ctx);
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
            DiagnosticContext.clear();
        }
    }
}
