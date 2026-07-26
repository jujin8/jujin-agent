package com.jujin.agent.analyst;

import com.jujin.agent.analyst.contract.PlanInput;
import com.jujin.agent.analyst.contract.PlanOutput;
import com.jujin.agent.analyst.debate.DebateNeutral;
import com.jujin.agent.analyst.debate.Observer;
import com.jujin.agent.analyst.analyst.CatalystHunter;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Node;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code core:plan} DAG 节点 — 投资计划生成。
 *
 * <p>根据分析师报告、辩论、中立评审、观察员意见、催化事件，
 * 生成结构化投资计划（入场区间、止损、目标价、持仓周期等）。
 *
 * <p>注册方式（在 {@code AnalyseGraph.registerMarkers()} 中）：
 * <pre>{code}
 * idx.register(planMaker::accept, Set.of("core:plan"));
 * </pre>
 */
public final class PlanMaker {

    private static final Logger LOG = LoggerFactory.getLogger(PlanMaker.class);

    private final LlmClient deepLlm;
    private final int debateRounds;
    private final int riskRounds;

    @Inject
    public PlanMaker(@Inject("deep") LlmClient deepLlm,
                     @Value("${DIAGNOSIS_DEBATE_ROUNDS:3}") int debateRounds,
                     @Value("${DIAGNOSIS_RISK_ROUNDS:2}") int riskRounds) {
        this.deepLlm = deepLlm;
        this.debateRounds = debateRounds;
        this.riskRounds = riskRounds;
    }

    /** 执行投资计划生成。被 {@code FlowEngine} 调用。 */
    public void accept(FlowContext ctx, Node node) {
        var input = new PlanInput(ctx);
        String context = input.styleCtx() + "\n\n"
            + input.buildContext(debateRounds)
            + "\n=== 中立方裁判 ===\n" + DebateNeutral.buildContext(ctx)
            + "\n=== 观察员 ===\n" + Observer.buildContext(ctx)
            + "\n=== 催化事件 ===\n" + CatalystHunter.buildContext(ctx);
        var result = LlmNodeRunner.call(ctx, "投资计划", deepLlm,
            DiagnosisPrompts.plan(input.market()),
            () -> context,
            msg -> PlanOutput.commitError(ctx, msg),
            "plan");
        if (result == null) return;
        PlanOutput.commit(ctx, new PlanOutput.PlanResult(
            NodeOutput.nv(result, KEY.LLM_PLAN, "投资计划生成失败"),
            NodeOutput.nv(result, KEY.LLM_PLAN_ENTRY_RANGE, ""),
            NodeOutput.nv(result, KEY.LLM_PLAN_STOP_LOSS, ""),
            NodeOutput.nv(result, KEY.LLM_PLAN_TARGET, ""),
            NodeOutput.nv(result, KEY.LLM_PLAN_HORIZON, "中期"),
            NodeOutput.nv(result, KEY.LLM_PLAN_RISK_REWARD, "中性"),
            result.get(KEY.LLM_PLAN_CATALYSTS) != null
                ? result.get(KEY.LLM_PLAN_CATALYSTS).toString() : null,
            NodeOutput.nv(result, KEY.LLM_PLAN_OVERALL_BIAS, "neutral")));
    }
}
