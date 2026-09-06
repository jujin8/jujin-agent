package com.jujin.agent.analyst;

import com.jujin.agent.analyst.analyst.*;
import com.jujin.agent.analyst.debate.*;
import com.jujin.agent.analyst.manager.ResearchManager;
import com.jujin.freeway.flow.*;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;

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

    // ── 配置 ──────────────────────────────────────────────
    @Value("${DIAGNOSIS_DEBATE_ROUNDS:" + KEY.DEFAULT_DEBATE_ROUNDS + "}") private int debateRounds;
    @Value("${DIAGNOSIS_RISK_ROUNDS:" + KEY.DEFAULT_RISK_ROUNDS + "}") private int riskRounds;

    // ── 引擎 + 缓存 ──────────────────────────────────────
    private final FlowEngine engine;
    private volatile boolean engineReady;
    private volatile Graph cachedGraph;
    private volatile String dagJson;

    // ═══ IoC 子组件（marker 注册用，构造器注入） ═══
    private final AnalystMarket marketAnalyst;
    private final AnalystFundamentals fundamentalsAnalyst;
    private final AnalystSentiment sentimentAnalyst;
    private final AnalystNews newsAnalyst;
    private final AnalystPolicy policyAnalyst;
    private final AnalystLockup lockupAnalyst;
    private final AnalystHotMoney hotMoneyAnalyst;
    private final PlanMaker planMaker;
    private final TradePlanner tradePlanner;
    private final PmDecider pmDecider;
    private final DataAssembler dataAssembler;
    private final QualityGuard qualityGuard;
    private final ResearchManager researchManager;
    private final DebateBullBear debateManager;
    private final DebateRisk riskDebate;
    private final DebateNeutral neutralDebate;
    private final Observer observer;
    private final AssumptionExtractor assumptionExtractor;
    private final CatalystHunter catalystHunter;
    private final CompletenessGate completenessGate;

    @Inject
    public GraphSetup(
            FlowEngine engine,
            AnalystMarket marketAnalyst,
            AnalystFundamentals fundamentalsAnalyst,
            AnalystSentiment sentimentAnalyst,
            AnalystNews newsAnalyst,
            AnalystPolicy policyAnalyst,
            AnalystLockup lockupAnalyst,
            AnalystHotMoney hotMoneyAnalyst,
            PlanMaker planMaker,
            TradePlanner tradePlanner,
            PmDecider pmDecider,
            DataAssembler dataAssembler,
            QualityGuard qualityGuard,
            ResearchManager researchManager,
            DebateBullBear debateManager,
            DebateRisk riskDebate,
            DebateNeutral neutralDebate,
            Observer observer,
            AssumptionExtractor assumptionExtractor,
            CatalystHunter catalystHunter,
            CompletenessGate completenessGate) {
        this.engine = engine;
        this.marketAnalyst = marketAnalyst;
        this.fundamentalsAnalyst = fundamentalsAnalyst;
        this.sentimentAnalyst = sentimentAnalyst;
        this.newsAnalyst = newsAnalyst;
        this.policyAnalyst = policyAnalyst;
        this.lockupAnalyst = lockupAnalyst;
        this.hotMoneyAnalyst = hotMoneyAnalyst;
        this.planMaker = planMaker;
        this.tradePlanner = tradePlanner;
        this.pmDecider = pmDecider;
        this.dataAssembler = dataAssembler;
        this.qualityGuard = qualityGuard;
        this.researchManager = researchManager;
        this.debateManager = debateManager;
        this.riskDebate = riskDebate;
        this.neutralDebate = neutralDebate;
        this.observer = observer;
        this.assumptionExtractor = assumptionExtractor;
        this.catalystHunter = catalystHunter;
        this.completenessGate = completenessGate;
    }

    // ═══════════════════════════════════════════════════════
    // Public API
    // ═══════════════════════════════════════════════════════

    /** 确保引擎就绪（init interceptor + register markers + validate）。幂等。 */
    public void ensureReady() {
        if (engineReady) return;
        synchronized (this) {
            if (engineReady) return;
            // 预加载 DAG（赋值 dagJson），确保外部在诊断前读取 getDagJson() 非 null
            getGraph();
            engine.addInterceptor(new DiagnosisInterceptor());
            registerMarkers();
            validateGraphMarkers();
            // 契约校验已恢复：历史 FIXME"validate() hangs on debate:bear_2"的根因是
            // nodeContract 的 Set.of 重复 key（debate_summary 与 KEY.summary 同 key）抛
            // IllegalArgumentException，校验线程异常死亡被误判为挂起 — 已修复去重。
            PipelineContract.validate(registeredMarkers);
            engineReady = true;
        }
    }

    public String getDagJson()  { return dagJson; }
    public int debateRounds()   { return debateRounds; }
    public int riskRounds()     { return riskRounds; }
    public FlowEngine engine()  { return engine; }

    /** 构建并缓存 DAG 图（synchronized：ensureReady 内已加锁；直接调 getGraph 的并发首诊不再重复解析）。 */
    public synchronized Graph getGraph() {
        Graph g = cachedGraph;
        if (g != null) return g;
        try {
            dagJson = new String(getClass().getClassLoader()
                .getResourceAsStream("graphs/stock-diagnosis.json").readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
            cachedGraph = com.jujin.freeway.flow.GraphSpec.fromText(dagJson).create();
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
        // 统一经 reg() 注册 — 同时记录已注册 marker 集合（新框架 FlowMarkerIndex
        // 已移除 knownMarkers()，校验由本类自持集合完成）
        reg(idx, dataAssembler::accept,        Set.of("core:collect"));
        reg(idx, qualityGuard::accept,         Set.of("core:quality_gate"));
        reg(idx, (c, n) -> assumptionExtractor.extract(c), Set.of("core:assumptions"));
        reg(idx, (c, n) -> researchManager.synthesize(c),  Set.of("core:manager"));
        reg(idx, (c, n) -> catalystHunter.hunt(c),         Set.of("core:catalyst"));
        reg(idx, planMaker::accept,            Set.of("core:plan"));
        reg(idx, tradePlanner::accept,         Set.of("core:trader"));
        reg(idx, (c, n) -> completenessGate.check(c), Set.of("core:completeness"));
        reg(idx, pmDecider::accept,            Set.of("core:pm"));
        reg(idx, (c, n) -> neutralDebate.evaluate(c, debateRounds), Set.of("core:neutral_debate"));
        reg(idx, (c, n) -> observer.observe(c, debateRounds),       Set.of("core:observer"));

        // Analysts — DAG uses short role names (e.g. "analyst:market"), not ROLE constants
        reg(idx, (c, n) -> marketAnalyst.analyze(c),       Set.of("analyst:market"));
        reg(idx, (c, n) -> fundamentalsAnalyst.analyze(c), Set.of("analyst:fundamentals"));
        reg(idx, (c, n) -> sentimentAnalyst.analyze(c),    Set.of("analyst:sentiment"));
        reg(idx, (c, n) -> newsAnalyst.analyze(c),         Set.of("analyst:news"));
        reg(idx, (c, n) -> policyAnalyst.analyze(c),       Set.of("analyst:policy"));
        reg(idx, (c, n) -> lockupAnalyst.analyze(c),       Set.of("analyst:lockup"));
        reg(idx, (c, n) -> hotMoneyAnalyst.analyze(c),     Set.of("analyst:hot_money"));

        // 辩论 + 风险 — 多轮
        for (int r = 0; r < debateRounds; r++) {
            final int round = r;
            reg(idx, (c, n) -> debateManager.runDebateRound("bull", round, c), Set.of("debate:bull_" + round));
            reg(idx, (c, n) -> debateManager.runDebateRound("bear", round, c), Set.of("debate:bear_" + round));
        }
        for (int r = 0; r < riskRounds; r++) {
            final int round = r;
            reg(idx, (c, n) -> riskDebate.runRound("aggressive", round, c),   Set.of("risk:agg_" + round));
            reg(idx, (c, n) -> riskDebate.runRound("conservative", round, c), Set.of("risk:con_" + round));
            reg(idx, (c, n) -> riskDebate.runRound("neutral", round, c),      Set.of("risk:neu_" + round));
        }
    }

    /** 注册 + 记录（配合新框架 FlowMarkerIndex — 不再暴露已知 marker 查询）。 */
    private void reg(com.jujin.freeway.flow.FlowMarkerIndex idx,
                     com.jujin.freeway.flow.TaskComponent component, Set<String> markers) {
        idx.register(component, markers);
        registeredMarkers.addAll(markers);
    }

    private final Set<String> registeredMarkers = new java.util.HashSet<>();

    private void validateGraphMarkers() {
        var graphMarkers = new java.util.HashSet<String>();
        for (var node : getGraph().getNodes().values()) {
            var task = node.getTask();
            if (task != null && task.isMarkerRef())
                graphMarkers.addAll(task.getMarkerNames());
        }
        graphMarkers.removeAll(registeredMarkers);
        if (!graphMarkers.isEmpty())
            throw new IllegalStateException(
                "JSON graph references markers with no registered handler: " + graphMarkers
                + ". Check DIAGNOSIS_DEBATE_ROUNDS/DIAGNOSIS_RISK_ROUNDS vs graph definition.");
    }
}
