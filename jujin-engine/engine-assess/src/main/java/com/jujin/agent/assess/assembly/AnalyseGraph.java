package com.jujin.agent.assess.assembly;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.assess.core.DiagnosisEvent;

import com.jujin.agent.assess.core.ClientDisconnectedException;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.assess.core.DiagnosisResult;

import com.jujin.agent.assess.node.ReflectionEngine;

import com.jujin.agent.assess.node.ResultAssembler;

import com.jujin.agent.assess.core.InvestStyle;

import com.jujin.agent.assess.engine.DiagnosisEngine;

import com.jujin.agent.assess.store.NodeDetailCache;
import com.jujin.agent.assess.store.NodeDetailStore;

import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;

import com.jujin.agent.storage.*;
import com.jujin.agent.runtime.identity.LlmAccountContext;
import com.jujin.freeway.flow.*;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.Set;
import com.jujin.agent.market.event.DiagnosticContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.event.MetricEvent;
import com.jujin.agent.market.event.NotifyEvent;
import com.jujin.agent.market.client.TickerNormalizer;
import com.jujin.agent.market.client.TickerResolver;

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

    /**
     * light 模式不会走 mode_gate_1/3 的 full 分支，但这些分支里的 inclusive
     * join 会被 flow engine 的 dead-path 记账当成“永远到不齐”。这是图和
     * {@code FlowEngine} 对“故意跳过整条分支”的语义差异，不是诊断失败：
     * light 路径已经产出 plan/trader/pm 时，忽略这些 full-only join 的
     * dead end；full 模式仍然严格要求所有 join 到齐。
     */
    private static final Set<String> LIGHT_INACTIVE_JOINS = Set.of(
        "post_debate_join", "risk_join_0", "risk_join_1", "pre_pm_join");

    private final InvestStyle investStyle;
    private final DiagnosisMemories memories;
    private final EventBus eventBus;
    private final PipelineAssembly assembly;
    private final ResultAssembler resultAssembler;
    private final FlowEngine engine;
    private final ReflectionEngine reflectionEngine;
    private final NodeDetailStore nodeDetails;

    public AnalyseGraph(@Inject DiagnosisMemories memories,
                        @Inject EventBus eventBus,
                        @Inject PipelineAssembly assembly,
                        @Inject FlowEngine engine,
                        @Inject ReflectionEngine reflectionEngine,
                        @Inject InvestStyle investStyle,
                        @Inject NodeDetailStore nodeDetails) {
        this.memories = memories;
        this.eventBus = eventBus;
        this.assembly = assembly;
        this.engine = engine;
        this.reflectionEngine = reflectionEngine;
        this.resultAssembler = new ResultAssembler(assembly.debateRounds(), assembly.riskRounds());
        this.investStyle = investStyle;
        this.nodeDetails = nodeDetails;
    }

    // ═══════════════════════════════════════════════════════════════
    // DiagnosisEngine interface
    // ═══════════════════════════════════════════════════════════════

    @Override
    public DiagnosisResult diagnose(String accountId, String ticker, Market market,
                                    DiagnosisEvent.Listener listener,
                                    String investStyleOverride) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting diagnosis for {} ({}) style={}", ticker, code,
            investStyleOverride != null ? investStyleOverride : investStyle.id());
        return runGraph(accountId, code, market, "full", listener, investStyleOverride);
    }


    @Override
    public DiagnosisResult diagnoseLight(String accountId, String ticker, Market market,
                                         DiagnosisEvent.Listener listener,
                                         String investStyleOverride) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting LIGHT diagnosis for {} ({})", ticker, code);
        return runGraph(accountId, code, market, "light", listener, investStyleOverride);
    }

    public DiagnosisResult diagnoseWithDate(String ticker, Market market, LocalDate backtestDate) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting backtest diagnosis for {} ({}) as-of {}", ticker, code, backtestDate);
        DiagnosticContext.set(code, market.name());
        try {
            assembly.ensureReady();
            FlowContext ctx = FlowContext.of();
            ctx.put(KEY.ACCOUNT_ID, DiagnosisEngine.REPLAY_ACCOUNT);
            ctx.put(KEY.CODE, code); ctx.put(KEY.MARKET, market); ctx.put(KEY.MODE, "full");
            ctx.put(KEY.BACKTEST_DATE, backtestDate);
            ctx.put(KEY.INVEST_STYLE_CTX, investStyle.toContext());
            ctx.put(KEY.INVEST_STYLE_ID, investStyle.id());
            engine.run(assembly.getGraph(), ctx);
            // 与实时路径一致的关键节点失败早退 — 否则 ResultAssembler 用默认值拼出
            // HOLD 半成品，被回测当有效信号计入胜率（调用方 catch 后跳过该日期）
            String nodeErr = firstNodeError(ctx, "pm", "plan", "trader");
            if (nodeErr != null) {
                throw new IllegalStateException("key node failed (" + nodeErr + ")");
            }
            return resultAssembler.build(code, ctx, "full");
        } finally {
            DiagnosticContext.clear();
        }
    }

    /**
     * light 模式下，full-only 分支的 join 会被 flow engine 记为 dead end。
     * 只在 light 且 light 路径已经产出 PM 决策时容忍，避免掩盖真正的死路。
     */
    static boolean ignorableLightDeadEnd(String mode, FlowContext ctx, Throwable error) {
        if (!"light".equals(mode) || ctx == null
            || !(error instanceof com.jujin.freeway.flow.FlowException)) {
            return false;
        }
        if (ctx.getAs(KEY.PM_DECISION) == null) return false;
        String message = error.getMessage();
        if (message == null) return false;
        String marker = "dead end at node '";
        int start = message.indexOf(marker);
        if (start < 0) return false;
        int from = start + marker.length();
        int end = message.indexOf('\'', from);
        if (end < 0) return false;
        return LIGHT_INACTIVE_JOINS.contains(message.substring(from, end));
    }

    /** 返回第一个关键节点失败的错误信息（无失败返回 null）。 */
    private static String firstNodeError(FlowContext ctx, String... nodes) {
        for (String n : nodes) {
            String err = ctx.getAs(KEY.error(n));
            if (err != null) return n + ": " + err;
        }
        return null;
    }

    // ═══════════════════════════════════════════════════════════════
    // Reflection (DiagnosisEngine interface)
    // ═══════════════════════════════════════════════════════════════

    public void resolvePending(String accountId, String code, Market market,
                               DiagnosisMemory.PastEntry pending, String investStyle) {
        reflectionEngine.resolvePending(accountId, code, market, pending, investStyle);
    }

    public void resolveAllPending() {
        reflectionEngine.resolveAllPending();
    }

    // ═══════════════════════════════════════════════════════════════
    // Private: graph execution
    // ═══════════════════════════════════════════════════════════════

    private DiagnosisResult runGraph(String accountId, String code, Market market, String mode,
                                     DiagnosisEvent.Listener listener, String investStyleOverride) {
        // 回放/回测用 _replay：不绑定账户 → 用全局 key，不花某个用户的额度。
        String llmAccount = accountId == null || accountId.isBlank()
            || DiagnosisEngine.REPLAY_ACCOUNT.equals(accountId) ? null : accountId;
        try (var llmScope = LlmAccountContext.open(llmAccount)) {
        long t0 = System.currentTimeMillis();
        DiagnosticContext.set(code, market.name());
        try {
            assembly.ensureReady();
            FlowContext ctx = FlowContext.of();
            // 账户身份在入口写一次，节点内部（归因拦截器 / 账本写入）直接读
            ctx.put(KEY.ACCOUNT_ID, accountId == null || accountId.isBlank()
                ? DiagnosisEngine.REPLAY_ACCOUNT : accountId);
            ctx.put(KEY.CODE, code); ctx.put(KEY.MARKET, market); ctx.put(KEY.MODE, mode);
            if (listener != null) ctx.put(KEY.LISTENER, listener);
            // run 身份：取消检查要靠它在节点边界问"这条 run 被要求停了吗"
            if (listener instanceof com.jujin.agent.runtime.run.RunScoped scoped) {
                ctx.put(KEY.RUN_ID, scoped.runId().value());
            }
            InvestStyle activeStyle = investStyleOverride != null && !investStyleOverride.isBlank()
                ? InvestStyle.of(investStyleOverride) : investStyle;
            ctx.put(KEY.INVEST_STYLE_CTX, activeStyle.toContext());
            ctx.put(KEY.INVEST_STYLE_ID, activeStyle.id());

            if (eventBus != null) eventBus.publishEvent(new NotifyEvent.DiagnosisStarted(accountId, code, market.name()));
            if (eventBus != null) eventBus.publishEvent(new MetricEvent.DiagnosisStarted(code, market.name(), mode));

            if (memories != null) memories.forAccount(accountId).getPending(code).ifPresent(pending -> {
                try {
                    resolvePending(accountId, code, market, pending, pending.investStyle());
                } catch (Exception e) {
                    LOG.warn("Reflection resolve failed for {}: {}", code, e.getMessage());
                }
            });

            try {
                engine.run(assembly.getGraph(), ctx);
            } catch (Exception e) {
                // 客户端断线中止：静默上抛，不记失败事件（否则误发"诊股失败"通知）、
                // 不调 listener（已断线，error 事件只会再次触发中止信号）
                if (ClientDisconnectedException.causedBy(e)) {
                    LOG.debug("Diagnosis aborted for {}: client disconnected", code);
                    throw e instanceof RuntimeException re ? re : new IllegalStateException(e);
                }
                if (ignorableLightDeadEnd(mode, ctx, e)) {
                    // The full-only branch was deliberately skipped by mode_gate_1/3.
                    // Its joins never receive a real token; the light path already
                    // produced plan/trader/pm, so this must not become a failed
                    // diagnosis (which would make chat answer with a generic retry).
                    LOG.warn("Ignoring inactive full-branch dead end in light diagnosis: {}",
                        e.getMessage());
                } else {
                    long durationMs = System.currentTimeMillis() - t0;
                    LOG.error("Diagnosis failed for {} after {} ms", code, durationMs, e);
                    if (eventBus != null) {
                        eventBus.publishEvent(new NotifyEvent.DiagnosisFailed(accountId, code, e.getMessage()));
                        eventBus.publishEvent(new MetricEvent.DiagnosisFailure(code, market.name(), e.getMessage()));
                    }
                    // Send error SSE event before returning (avoid SSE disconnect)
                    if (listener != null) {
                        listener.onEvent(DiagnosisEvent.error("pm", "诊断失败",
                            100, e.getMessage() != null ? e.getMessage() : "未知错误"));
                    }
                    return DiagnosisResult.failed(code, market.name(), e.getMessage());
                }
            }
            // ── 关键节点失败早退 ──
            // LlmNodeRunner 失败时写 error_{node} 并 ctx.stop()（eval 正常返回）。
            // 若不在此拦截，ResultAssembler 会用默认值（HOLD/50%/0%）拼出半成品并
            // 入库 + markPending，污染历史与反思。plan/trader 失败会连带 pm 缺失，
            // 故三者任一失败均视为整体失败。
            String nodeErr = firstNodeError(ctx, "pm", "plan", "trader");
            if (nodeErr != null) {
                LOG.warn("Diagnosis aborted for {}: key node failed ({})", code, nodeErr);
                if (eventBus != null) {
                    eventBus.publishEvent(new NotifyEvent.DiagnosisFailed(accountId, code, nodeErr));
                    eventBus.publishEvent(new MetricEvent.DiagnosisFailure(code, market.name(), nodeErr));
                }
                return DiagnosisResult.failed(code, market.name(), nodeErr);
            }
            var result = resultAssembler.build(code, ctx, mode);
            // 保存节点明细缓存（按 策略+mode+日期，命中时前端可重放全部节点过程）
            try {
                LocalDate bt = ctx.getAs(KEY.BACKTEST_DATE);
                nodeDetails.save(accountId, code, market, activeStyle.id(), mode,
                    bt != null ? bt : MarketTime.today(), NodeDetailCache.collect(ctx, assembly.getGraph()));
            } catch (Exception e) {
                LOG.warn("NodeDetailCache save failed for {}: {}", code, e.getMessage());
            }
            if (listener != null) listener.onEvent(DiagnosisEvent.result(result));
            if (memories != null && result != null) memories.forAccount(accountId).markPending(code, activeStyle.id(), market, result);

            long durationMs = System.currentTimeMillis() - t0;
            if (eventBus != null && result != null) {
                eventBus.publishEvent(new NotifyEvent.DiagnosisDone(accountId, code, market.name(),
                    result.decision().name(),
                    result.confidence() != null ? result.confidence().intValue() : 0,
                    result.position() != null ? result.position().intValue() : 0));
                eventBus.publishEvent(new MetricEvent.DiagnosisSuccess(code, market.name(), durationMs));
            }
            LOG.info("Diagnosis complete for {}: decision={} confidence={} position={}% elapsed={}ms",
                code, result.decision(), result.confidence(), result.position(), durationMs);
            return result;
        } finally {
            DiagnosticContext.clear();
        }
        }
    }
}
