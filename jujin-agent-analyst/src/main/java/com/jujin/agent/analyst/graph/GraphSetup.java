package com.jujin.agent.analyst.graph;

import com.jujin.agent.analyst.core.KEY;

import com.jujin.agent.analyst.node.DataAssembler;

import com.jujin.agent.analyst.node.PmDecider;

import com.jujin.agent.analyst.node.TradePlanner;

import com.jujin.agent.analyst.node.PlanMaker;

import com.jujin.agent.analyst.contract.PipelineContract;

import com.jujin.agent.analyst.analyst.*;
import com.jujin.agent.analyst.debate.*;
import com.jujin.agent.analyst.manager.ResearchManager;
import com.jujin.freeway.flow.*;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;

/**
 * DAG 引擎装配器 — 负责 DAG 图构建、引擎初始化、handler 注册表和交叉校验。
 *
 * <p>从 {@link AnalyseGraph} 提取，职责单一：
 * <ul>
 *   <li>从 classpath JSON 加载 DAG 图</li>
 *   <li>把全部任务 handler 装配进 {@link TaskGraphDriver} 的名字表
 *       （v3：{@code @name} 解析归 driver，引擎加载后不可变）</li>
 *   <li>校验 JSON 与已注册 handler 的一致性</li>
 *   <li>暴露 DAG 元数据（dagJson、debateRounds 等）供外部消费</li>
 * </ul>
 */
public final class GraphSetup {

    // ── 配置 ──────────────────────────────────────────────
    @Symbol("${DIAGNOSIS_DEBATE_ROUNDS:" + KEY.DEFAULT_DEBATE_ROUNDS + "}") private int debateRounds;
    @Symbol("${DIAGNOSIS_RISK_ROUNDS:" + KEY.DEFAULT_RISK_ROUNDS + "}") private int riskRounds;

    // ── 装配 + 缓存 ─+
    private final TaskGraphDriver handlers;
    private volatile boolean ready;
    private volatile Graph cachedGraph;
    private volatile String dagJson;

    // ═══ IoC 子组件（handler 表装配用，构造器注入） ═══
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
            TaskGraphDriver handlers,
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
        this.handlers = handlers;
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

    /** 装配就绪：注册 handler 表 + 图交叉校验 + 契约校验。幂等。
     *  拦截器链已在 {@code AnalysisModule} bind 期贡献——引擎加载后不可变。 */
    public void ensureReady() {
        if (ready) return;
        synchronized (this) {
            if (ready) return;
            // 预加载 DAG（赋值 dagJson），确保外部在诊断前读取 getDagJson() 非 null
            getGraph();
            // 先在计划集上完成全部校验，再一次性提交注册 — 旧顺序
            // （register→validate）失败后 handler 已入表而 ready=false，此后
            // 每次重试都死于"already registered"，真因永久隐身。
            var planned = plannedHandlers();
            validateGraphTasks(planned.keySet());
            // 契约校验已恢复：历史 FIXME"validate() hangs on debate:bear_2"的根因是
            // nodeContract 的 Set.of 重复 key（debate_summary 与 KEY.summary 同 key）抛
            // IllegalArgumentException，校验线程异常死亡被误判为挂起 — 已修复去重。
            PipelineContract.validate(planned.keySet());
            planned.forEach(handlers::register);
            ready = true;
        }
    }

    public String getDagJson()  { return dagJson; }
    public int debateRounds()   { return debateRounds; }
    public int riskRounds()     { return riskRounds; }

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
    // Handler 表装配（@name → handler：解析归 driver，引擎不可变）
    // ═══════════════════════════════════════════════════════

    /** 计划注册的全部 handler（名字 → handler）；校验通过后才一次性提交进表。 */
    private java.util.Map<String, TaskHandler> plannedHandlers() {
        var m = new java.util.LinkedHashMap<String, TaskHandler>();
        m.put("core:collect", dataAssembler::accept);
        m.put("core:quality_gate", qualityGuard::accept);
        m.put("core:assumptions", (c, n) -> assumptionExtractor.extract(c));
        m.put("core:manager", (c, n) -> researchManager.synthesize(c));
        m.put("core:catalyst", (c, n) -> catalystHunter.hunt(c));
        m.put("core:plan", planMaker::accept);
        m.put("core:trader", tradePlanner::accept);
        m.put("core:completeness", (c, n) -> completenessGate.check(c));
        m.put("core:pm", pmDecider::accept);
        m.put("core:neutral_debate", (c, n) -> neutralDebate.evaluate(c, debateRounds));
        m.put("core:observer", (c, n) -> observer.observe(c, debateRounds));

        // Analysts — DAG uses short role names (e.g. "analyst:market"), not ROLE constants
        m.put("analyst:market", (c, n) -> marketAnalyst.analyze(c));
        m.put("analyst:fundamentals", (c, n) -> fundamentalsAnalyst.analyze(c));
        m.put("analyst:sentiment", (c, n) -> sentimentAnalyst.analyze(c));
        m.put("analyst:news", (c, n) -> newsAnalyst.analyze(c));
        m.put("analyst:policy", (c, n) -> policyAnalyst.analyze(c));
        m.put("analyst:lockup", (c, n) -> lockupAnalyst.analyze(c));
        m.put("analyst:hot_money", (c, n) -> hotMoneyAnalyst.analyze(c));

        // 辩论 + 风险 — 多轮
        for (int r = 0; r < debateRounds; r++) {
            final int round = r;
            m.put("debate:bull_" + round, (c, n) -> debateManager.runDebateRound("bull", round, c));
            m.put("debate:bear_" + round, (c, n) -> debateManager.runDebateRound("bear", round, c));
        }
        for (int r = 0; r < riskRounds; r++) {
            final int round = r;
            m.put("risk:agg_" + round, (c, n) -> riskDebate.runRound("aggressive", round, c));
            m.put("risk:con_" + round, (c, n) -> riskDebate.runRound("conservative", round, c));
            m.put("risk:neu_" + round, (c, n) -> riskDebate.runRound("neutral", round, c));
        }
        return java.util.Collections.unmodifiableMap(m);
    }

    private void validateGraphTasks(java.util.Set<String> planned) {
        var referenced = new java.util.HashSet<String>();
        for (var node : getGraph().nodes().values()) {
            var task = node.task();
            if (task != null && task.isHandlerRef())
                referenced.add(task.description().substring(1));
        }
        referenced.removeAll(planned);
        if (!referenced.isEmpty())
            throw new IllegalStateException(
                "JSON graph references task names with no registered handler: " + referenced
                + ". Check DIAGNOSIS_DEBATE_ROUNDS/DIAGNOSIS_RISK_ROUNDS vs graph definition.");
    }
}
