package com.jujin.agent.assess.node;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.core.TaskProvider;
import com.jujin.agent.assess.debate.DebateBullBear;
import com.jujin.agent.assess.debate.DebateNeutral;
import com.jujin.agent.assess.debate.DebateRisk;
import com.jujin.agent.assess.debate.Observer;
import com.jujin.agent.assess.analyst.AssumptionExtractor;
import com.jujin.agent.assess.analyst.CatalystHunter;
import com.jujin.agent.assess.manager.ResearchManager;
import com.jujin.freeway.flow.TaskHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 非分析师节点的 {@code @name} 表 —— 从 `PipelineAssembly.plannedHandlers()` 搬出来的那一半。
 *
 * <h2>为什么搬到这里</h2>
 * 那张表原先是装配器里的 20 行 {@code m.put(...)}，其中 7 行是分析师。分析师本来就在
 * 容器里以 {@code List<Analyst>} 存在，装配器却逐个写死 —— 于是"加一个分析师"要改三处
 * （类、接线、装配器）。现在：
 * <ul>
 *   <li><b>分析师</b>：装配器按 {@code List<Analyst>} 自动展开成 {@code analyst:<role>}，
 *       加人只动接线，装配器不用改；</li>
 *   <li><b>其余节点</b>（含按轮数展开的辩论/风险）：由本类声明，装配器只认
 *       {@link TaskProvider} 接口。</li>
 * </ul>
 *
 * <p>轮数在这里读 {@code DIAGNOSIS_DEBATE_ROUNDS} / {@code DIAGNOSIS_RISK_ROUNDS}：
 * 图里 {@code @debate:bull_2} 这类名字的**数量**由它们决定，装配期交叉校验会挡住
 * "配置与图不一致"（那是这张表最常见的错，报错里直接列出缺的名字）。
 */
public final class NodeTasks implements TaskProvider {

    @Symbol("${DIAGNOSIS_DEBATE_ROUNDS:" + KEY.DEFAULT_DEBATE_ROUNDS + "}") private int debateRounds;
    @Symbol("${DIAGNOSIS_RISK_ROUNDS:" + KEY.DEFAULT_RISK_ROUNDS + "}") private int riskRounds;

    private final DataAssembler dataAssembler;
    private final QualityGuard qualityGuard;
    private final AssumptionExtractor assumptionExtractor;
    private final ResearchManager researchManager;
    private final CatalystHunter catalystHunter;
    private final PlanMaker planMaker;
    private final TradePlanner tradePlanner;
    private final CompletenessGate completenessGate;
    private final PmDecider pmDecider;
    private final DebateNeutral neutralDebate;
    private final Observer observer;
    private final DebateBullBear debateManager;
    private final DebateRisk riskDebate;

    @Inject
    public NodeTasks(DataAssembler dataAssembler,
                     QualityGuard qualityGuard,
                     AssumptionExtractor assumptionExtractor,
                     ResearchManager researchManager,
                     CatalystHunter catalystHunter,
                     PlanMaker planMaker,
                     TradePlanner tradePlanner,
                     CompletenessGate completenessGate,
                     PmDecider pmDecider,
                     DebateNeutral neutralDebate,
                     Observer observer,
                     DebateBullBear debateManager,
                     DebateRisk riskDebate) {
        this.dataAssembler = dataAssembler;
        this.qualityGuard = qualityGuard;
        this.assumptionExtractor = assumptionExtractor;
        this.researchManager = researchManager;
        this.catalystHunter = catalystHunter;
        this.planMaker = planMaker;
        this.tradePlanner = tradePlanner;
        this.completenessGate = completenessGate;
        this.pmDecider = pmDecider;
        this.neutralDebate = neutralDebate;
        this.observer = observer;
        this.debateManager = debateManager;
        this.riskDebate = riskDebate;
    }

    public int debateRounds() { return debateRounds; }
    public int riskRounds()   { return riskRounds; }

    @Override
    public Map<String, TaskHandler> tasks() {
        var m = new LinkedHashMap<String, TaskHandler>();
        m.put("core:collect", dataAssembler::accept);
        m.put("core:quality_gate", qualityGuard::accept);
        m.put("core:assumptions", (c, n) -> assumptionExtractor.extract(c));
        m.put("core:manager", (c, n) -> researchManager.synthesize(c));
        m.put("core:stage_catalyst", (c, n) -> catalystHunter.hunt(c));
        m.put("core:plan", planMaker::accept);
        m.put("core:trader", tradePlanner::accept);
        m.put("core:completeness", (c, n) -> completenessGate.check(c));
        m.put("core:pm", pmDecider::accept);
        m.put("core:neutral_debate", (c, n) -> neutralDebate.evaluate(c, debateRounds));
        m.put("core:observer", (c, n) -> observer.observe(c, debateRounds));

        for (int r = 0; r < debateRounds; r++) {
            final int round = r;
            m.put("debate:bull_" + round, (c, n) -> debateManager.runDebateRound("bull", round, c));
            m.put("debate:bear_" + round, (c, n) -> debateManager.runDebateRound("bear", round, c));
        }
        for (int r = 0; r < riskRounds; r++) {
            final int round = r;
            m.put("risk:aggressive_" + round, (c, n) -> riskDebate.runRound("aggressive", round, c));
            m.put("risk:conservative_" + round, (c, n) -> riskDebate.runRound("conservative", round, c));
            m.put("risk:neutral_" + round, (c, n) -> riskDebate.runRound("neutral", round, c));
        }
        return Collections.unmodifiableMap(m);
    }
}
