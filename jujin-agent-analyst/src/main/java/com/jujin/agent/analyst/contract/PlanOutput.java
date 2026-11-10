package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.core.KEY;
import com.jujin.agent.analyst.core.NodeOutput;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:plan} 节点的类型安全写入契约。
 *
 * <p>仅提交 {@code makePlan} 真正写出的 KEY。
 * 所有写入通过 {@link #commit(FlowContext, PlanResult)} 完成，
 * 不允许直接 {@code ctx.put(KEY.xxx, ...)}。
 *
 * <p>当 {@code makePlan} 提取到独立类时，本类一并迁移。
 */
public final class PlanOutput {

    private PlanOutput() {}

    /** 将 LLM 结构化解码结果写入 FlowContext。 */
    public static void commit(FlowContext ctx, PlanResult result) {
        ctx.put(KEY.INVESTMENT_PLAN, result.plan());
        ctx.put(KEY.LLM_PLAN_ENTRY_RANGE, result.entryRange());
        ctx.put(KEY.LLM_PLAN_STOP_LOSS, result.stopLoss());
        ctx.put(KEY.LLM_PLAN_TARGET, result.target());
        ctx.put(KEY.LLM_PLAN_HORIZON, result.horizon());
        ctx.put(KEY.LLM_PLAN_RISK_REWARD, result.riskReward());
        if (result.catalysts() != null) {
            ctx.put(KEY.LLM_PLAN_CATALYSTS, result.catalysts());
        }
        NodeOutput.put(ctx, "plan", result.plan(), result.bias());
    }

    /** LLM 调用失败时的回退写入。 */
    public static void commitError(FlowContext ctx, String errorMsg) {
        ctx.put(KEY.INVESTMENT_PLAN, errorMsg);
        NodeOutput.put(ctx, "plan", errorMsg, "neutral");
    }

    /**
     * LLM 解析结果 — 和解码后的 {@code PlanOutput.commit()} 保持同步。
     *
     * <p>当新增/删除一个输出字段时，同时改这里和 {@link #commit}。
     * 不会影响其它任何节点。
     */
    public record PlanResult(
            String plan,
            String entryRange,
            String stopLoss,
            String target,
            String horizon,
            String riskReward,
            String catalysts,
            String bias) {}
}
