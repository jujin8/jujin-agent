package com.jujin.agent.analyst;

import com.jujin.agent.analyst.analyst.*;
import com.jujin.agent.analyst.debate.*;
import com.jujin.agent.analyst.manager.ResearchManager;
import com.jujin.freeway.flow.*;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;

/**
 * DAG 引擎装配器 — 负责 DAG 图构建、引擎初始化、marker 注册和交叉校验。
 *
 * <p>从 {@link AnalyseGraph} 提取，职责单一：
 * <ul>
 *   <li>从 classpath JSON 加载 DAG 图</li>
 *   <li>初始化 {@link FlowEngine} 并注册全部 marker handler</li>
 *   <li>校验 JSON 与已注册 marker 的一致性</li>
 *   <li>暴露 DAG 元数据（dagJson、debateRounds 等）供外部消费</li>
 * </ul>
 */
public final class GraphSetup {

    private static final Logger LOG = LoggerFactory.getLogger(GraphSetup.class);

    // ── 配置 ──────────────────────────────────────────────
    @Value("${DIAGNOSIS_DEBATE_ROUNDS:3}") private int debateRounds;
    @Value("${DIAGNOSIS_RISK_ROUNDS:2}") private int riskRounds;

    // ── 引擎 + 缓存 ──────────────────────────────────────
    private final FlowEngine engine;
    private volatile boolean engineReady;
    private volatile Graph cachedGraph;
    private volatile String dagJson;

    // ═══ IoC field-injected 子组件（全为 marker 注册用） ═══
    @Inject private AnalystMarket marketAnalyst;
    @Inject private AnalystFundamentals fundamentalsAnalyst;
    @Inject private AnalystSentiment sentimentAnalyst;
    @Inject private AnalystNews newsAnalyst;
    @Inject private AnalystPolicy policyAnalyst;
    @Inject private AnalystLockup lockupAnalyst;
    @Inject private AnalystHotMoney hotMoneyAnalyst;
    @Inject private AnalystLimitUp limitUpAnalyst;
    @Inject private AnalystOptions optionsAnalyst;
    @Inject private PlanMaker planMaker;
    @Inject private TradePlanner tradePlanner;
    @Inject private PmDecider pmDecider;
    @Inject private DataAssembler dataAssembler;
    @Inject private QualityGuard qualityGuard;
    @Inject private ResearchManager researchManager;
    @Inject private DebateBullBear debateManager;
    @Inject private DebateRisk riskDebate;
    @Inject private DebateNeutral neutralDebate;
    @Inject private Observer observer;
    @Inject private AssumptionExtractor assumptionExtractor;
    @Inject private CatalystHunter catalystHunter;
    @Inject private CompletenessGate completenessGate;

    @Inject
    public GraphSetup(FlowEngine engine) {
        this.engine = engine;
    }

    // ═══════════════════════════════════════════════════════
    // Public API
    // ═══════════════════════════════════════════════════════

    /** 确保引擎就绪（init interceptor + register markers + validate）。幂等。 */
    public void ensureReady() {
        if (engineReady) return;
        synchronized (this) {
            if (engineReady) return;
            engine.addInterceptor(new DiagnosisInterceptor());
            registerMarkers();
            validateGraphMarkers();
            PipelineContract.validate(engine.markerIndex().knownMarkers());
            engineReady = true;
        }
    }

    public String getDagJson()  { return dagJson; }
    public int debateRounds()   { return debateRounds; }
    public int riskRounds()     { return riskRounds; }
    public FlowEngine engine()  { return engine; }

    /** 构建并缓存 DAG 图。 */
    public Graph getGraph() {
        Graph g = cachedGraph;
        if (g != null) return g;
        try {
            dagJson = new String(getClass().getClassLoader()
                .getResourceAsStream("graphs/stock-diagnosis.json").readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
            cachedGraph = com.jujin.freeway.flow.v2.GraphSpec2.fromText(dagJson).create();
            return cachedGraph;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Failed to load diagnosis graph", e);
        }
    }

    // ═══════════════════════════════════════════════════════
    // Marker 注册
    // ═══════════════════════════════════════════════════════

    private void registerMarkers() {
        var idx = engine.markerIndex();
        idx.register(dataAssembler::accept,        Set.of("core:collect"));
        idx.register(qualityGuard::accept,         Set.of("core:quality_gate"));
        idx.register((c, n) -> assumptionExtractor.extract(c), Set.of("core:assumptions"));
        idx.register((c, n) -> researchManager.synthesize(c),  Set.of("core:manager"));
        idx.register((c, n) -> catalystHunter.hunt(c),         Set.of("core:catalyst"));
        idx.register(planMaker::accept,            Set.of("core:plan"));
        idx.register(tradePlanner::accept,         Set.of("core:trader"));
        idx.register((c, n) -> completenessGate.check(c), Set.of("core:completeness"));
        idx.register(pmDecider::accept,            Set.of("core:pm"));
        idx.register((c, n) -> neutralDebate.evaluate(c, debateRounds), Set.of("core:neutral_debate"));
        idx.register((c, n) -> observer.observe(c, debateRounds),       Set.of("core:observer"));

        // 7 analysts — map role → instance, iterate AnalystRegistry
        Map<String, java.util.function.Consumer<FlowContext>> analystMap = Map.of(
            "market", marketAnalyst::analyze,
            "fundamentals", fundamentalsAnalyst::analyze,
            "sentiment", sentimentAnalyst::analyze,
            "news", newsAnalyst::analyze,
            "policy", policyAnalyst::analyze,
            "lockup", lockupAnalyst::analyze,
            "hot_money", hotMoneyAnalyst::analyze,
            "limit_up", limitUpAnalyst::analyze,
            "options", optionsAnalyst::analyze);
        for (var a : AnalystRegistry.ALL) {
            var handler = analystMap.get(a.role());
            if (handler != null) idx.register((c, n) -> handler.accept(c), Set.of("analyst:" + a.role()));
        }

        // 辩论 + 风险 — 多轮
        for (int r = 0; r < debateRounds; r++) {
            final int round = r;
            idx.register((c, n) -> debateManager.runDebateRound("bull", round, c), Set.of("debate:bull_" + round));
            idx.register((c, n) -> debateManager.runDebateRound("bear", round, c), Set.of("debate:bear_" + round));
        }
        for (int r = 0; r < riskRounds; r++) {
            final int round = r;
            idx.register((c, n) -> riskDebate.runRound("aggressive", round, c),   Set.of("risk:agg_" + round));
            idx.register((c, n) -> riskDebate.runRound("conservative", round, c), Set.of("risk:con_" + round));
            idx.register((c, n) -> riskDebate.runRound("neutral", round, c),      Set.of("risk:neu_" + round));
        }
    }

    private void validateGraphMarkers() {
        var known = engine.markerIndex().knownMarkers();
        var graphMarkers = new java.util.HashSet<String>();
        for (var node : getGraph().getNodes().values()) {
            var task = node.getTask();
            if (task != null && task.isMarkerRef())
                graphMarkers.addAll(task.getMarkerNames());
        }
        graphMarkers.removeAll(known);
        if (!graphMarkers.isEmpty())
            throw new IllegalStateException(
                "JSON graph references markers with no registered handler: " + graphMarkers
                + ". Check DIAGNOSIS_DEBATE_ROUNDS/DIAGNOSIS_RISK_ROUNDS vs graph definition.");
    }
}
