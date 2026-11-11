package com.jujin.agent.assess.node;

import com.jujin.agent.assess.core.NodeOutput;

import com.jujin.agent.assess.node.LlmNodeRunner;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.assess.render.DiagnosisPrompts;

import com.jujin.agent.assess.llm.LlmClient;

import com.jujin.agent.assess.contract.PlanInput;
import com.jujin.agent.assess.contract.PlanOutput;
import com.jujin.agent.assess.render.ContextBlocks;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Node;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;

/**
 * {@code core:plan} DAG 节点 — 投资计划生成。
 *
 * <p>根据分析师报告、辩论、中立评审、观察员意见、催化事件，
 * 生成结构化投资计划（入场区间、止损、目标价、持仓周期等）。
 */
public final class PlanMaker {

    private final LlmClient deepLlm;
    private final int debateRounds;

    @Inject
    public PlanMaker(@Inject("deep") LlmClient deepLlm,
                     @Symbol("${DIAGNOSIS_DEBATE_ROUNDS:" + KEY.DEFAULT_DEBATE_ROUNDS + "}") int debateRounds) {
        this.deepLlm = deepLlm;
        this.debateRounds = debateRounds;
    }

    /** 执行投资计划生成。被 {@code FlowEngine} 调用。 */
    public void accept(FlowContext ctx, Node node) {
        var input = new PlanInput(ctx);
        String context = input.styleCtx() + "\n\n"
            + input.buildContext(debateRounds)
            + "\n=== 中立方裁判 ===\n" + ContextBlocks.neutral(ctx)
            + "\n=== 观察员 ===\n" + ContextBlocks.observer(ctx)
            + "\n=== 催化事件 ===\n" + ContextBlocks.catalyst(ctx);
        var result = LlmNodeRunner.call(ctx, "投资计划", deepLlm,
    DiagnosisPrompts.plan(input.market()),
            () -> context,
            msg -> PlanOutput.commitError(ctx, msg),
            "plan",
            // 逐字输出：计划的正文段（llm_plan）。只在 SSE 端点生效，其余路径一行不变。
            new LlmNodeRunner.StreamPreview("llm_plan", "plan", "投资计划", 74));
        if (result == null) return;
        String plan = NodeOutput.nv(result, KEY.LLM_PLAN, null);
        if (plan == null) {
            // LLM 调用成功但契约破损（JSON 未解析/字段漂移）— 显式失败，不洗白
            // （旧实现把"投资计划生成失败"哨兵文本当正常计划入库，gate 计完整、
            //  trader/PM 消费失败文本）。
            String msg = "投资计划生成失败: LLM 响应缺少 " + KEY.LLM_PLAN
                + "（JSON 未解析或字段漂移）";
            PlanOutput.commitError(ctx, msg);
            ctx.put(KEY.error("plan"), msg);
            return;
        }
        PlanOutput.commit(ctx, new PlanOutput.PlanResult(
            plan,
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
