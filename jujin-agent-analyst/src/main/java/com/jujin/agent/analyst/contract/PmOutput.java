package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.KEY;
import com.jujin.agent.analyst.NodeOutput;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:pm} 节点的类型安全写入契约。
 *
 * <p>仅提交 {@code finalDecide} 真正写出的 KEY。
 * 当 {@code finalDecide} 提取到独立类时，本类一并迁移。
 */
public final class PmOutput {

    private PmOutput() {}

    /** 将 PM 决策结果写入 FlowContext。仓位自动 clamp 到 {@code maxPositionPct}。 */
    public static void commit(FlowContext ctx, String decision, String confidence,
                               String reasoning, int position, int maxPositionPct,
                               String risk, String exitPlan, String stockholdersPlan) {
        int clamped = Math.min(position, maxPositionPct);
        if (clamped != position) {
            // caller should have already logged this, but clamp defensively
            position = clamped;
        }
        ctx.put(KEY.PM_DECISION, decision);
        ctx.put(KEY.PM_CONFIDENCE, confidence);
        ctx.put(KEY.PM_REASONING, reasoning);
        ctx.put(KEY.PM_POSITION, String.valueOf(position));
        ctx.put(KEY.PM_RISK, risk);
        ctx.put(KEY.PM_EXIT_PLAN, exitPlan);
        ctx.put(KEY.PM_STOCKHOLDERS_PLAN, stockholdersPlan);
        String bias = switch (decision) {
            case "BUY"  -> "bullish";
            case "SELL" -> "bearish";
            default     -> "neutral";
        };
        NodeOutput.put(ctx, "pm", reasoning, bias);
    }

    /** LLM 调用失败时的回退写入。 */
    public static void commitError(FlowContext ctx, String errorMsg) {
        ctx.put(KEY.PM_DECISION, "HOLD");
        ctx.put(KEY.PM_CONFIDENCE, "50");
        ctx.put(KEY.PM_REASONING, "异常: " + errorMsg);
        ctx.put(KEY.PM_POSITION, "0");
        ctx.put(KEY.PM_RISK, "");
        ctx.put(KEY.PM_EXIT_PLAN, "");
        ctx.put(KEY.PM_STOCKHOLDERS_PLAN, "");
    }

    /** LLM 调用返回 null 时的回退写入。 */
    public static void commitNull(FlowContext ctx) {
        if (ctx.containsKey(KEY.PM_DECISION)) return; // commitError 已处理
        ctx.put(KEY.PM_DECISION, "HOLD");
        ctx.put(KEY.PM_CONFIDENCE, "50");
        ctx.put(KEY.PM_REASONING, "异常: callLlmNode returned null");
        ctx.put(KEY.PM_POSITION, "0");
        ctx.put(KEY.PM_RISK, "");
        ctx.put(KEY.PM_EXIT_PLAN, "");
        ctx.put(KEY.PM_STOCKHOLDERS_PLAN, "");
    }
}
