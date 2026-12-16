package com.jujin.agent.assess.contract;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.core.NodeOutput;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:pm} 节点的类型安全写入契约。
 *
 * <p>仅提交 {@code finalDecide} 真正写出的 KEY。
 * 当 {@code finalDecide} 提取到独立类时，本类一并迁移。
 */
public final class PmOutput {

    private PmOutput() {}

    /**
     * 将 PM 决策结果写入 FlowContext。
     *
     * <p>{@code position} 的语义固定为**新仓目标仓位**，不是现有持仓目标：
     * BUY/OVERWEIGHT 才允许正数，HOLD/UNDERWEIGHT/SELL 一律归零；
     * BUY/OVERWEIGHT 却没有正仓位时降级为 HOLD。现有持仓动作只写
     * {@code stockholdersPlan} 文本，不再用 position 表达。
     */
    public static void commit(FlowContext ctx, String decision, String confidence,
                               String reasoning, int position, int maxPositionPct,
                               String risk, String exitPlan, String stockholdersPlan,
                               String invalidation) {
        String normalizedDecision = decision == null ? "HOLD" : decision.toUpperCase();
        int normalizedPosition = Math.max(0, Math.min(position, maxPositionPct));
        if (!"BUY".equals(normalizedDecision) && !"OVERWEIGHT".equals(normalizedDecision)) {
            normalizedPosition = 0;
        } else if (normalizedPosition == 0) {
            normalizedDecision = "HOLD";
        }
        decision = normalizedDecision;
        position = normalizedPosition;
        ctx.put(KEY.PM_DECISION, decision);
        ctx.put(KEY.PM_CONFIDENCE, confidence);
        ctx.put(KEY.PM_REASONING, reasoning);
        ctx.put(KEY.PM_POSITION, String.valueOf(position));
        ctx.put(KEY.PM_RISK, risk);
        ctx.put(KEY.PM_EXIT_PLAN, exitPlan);
        ctx.put(KEY.PM_STOCKHOLDERS_PLAN, stockholdersPlan);
        // 结构化失效条件（JSON 数组）。空数组也写 —— 下游能区分"没给"与"给了空的"，
        // 而 null 会被读成"这一版还没这个字段"
        ctx.put(KEY.PM_INVALIDATION, invalidation == null || invalidation.isBlank() ? "[]" : invalidation);
        String bias = switch (decision) {
            case "BUY"  -> "bullish";
            case "SELL" -> "bearish";
            default     -> "neutral";
        };
        NodeOutput.put(ctx, "pm", reasoning, bias);
    }

    /**
     * **数据不足降级**写入 —— 不调 LLM，直接给"不构成决策建议"。
     *
     * <p>为什么这不是"少给一个建议"而是"更负责"：7 个分析师里 6 个失败时，
     * 后续辩论/计划/交易全是在**残缺输入**上做出来的 ——
     * 那不是谨慎的判断，那是幻觉的放大器。给个明确的"数据不足"比硬凑一个 BUY/HOLD 好。
     *
     * <p>同时写 `DEGRADED` 标记：让复盘统计能把"没结论"与"看了说 HOLD"分开
     * （否则账本会把降级当成"看空但没跌"记进胜率）。
     */
    public static void commitDegraded(FlowContext ctx, String reason) {
        ctx.put(KEY.DEGRADED, "true");
        ctx.put(KEY.DEGRADED_REASON, reason);
        ctx.put(KEY.PM_INVALIDATION, "[]");
        ctx.put(KEY.PM_DECISION, "HOLD");
        ctx.put(KEY.PM_CONFIDENCE, "0");
        ctx.put(KEY.PM_REASONING, "【数据不足，不构成决策建议】" + reason);
        ctx.put(KEY.PM_POSITION, "0");
        ctx.put(KEY.PM_RISK, "数据不足，无法评估");
        ctx.put(KEY.PM_EXIT_PLAN, "");
        ctx.put(KEY.PM_STOCKHOLDERS_PLAN, "");
        NodeOutput.put(ctx, "pm", "【数据不足，不构成决策建议】" + reason, "neutral");
    }

    /** LLM 调用失败时的回退写入。 */
    public static void commitError(FlowContext ctx, String errorMsg) {
        // 失败回退不是“看空/看不清”的真实判断：标记降级，禁止进入胜率/校准。
        ctx.put(KEY.DEGRADED, "true");
        ctx.put(KEY.DEGRADED_REASON, "PM 调用失败: " + errorMsg);
        ctx.put(KEY.PM_INVALIDATION, "[]");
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
        ctx.put(KEY.DEGRADED, "true");
        ctx.put(KEY.DEGRADED_REASON, "PM 返回 null");
        ctx.put(KEY.PM_INVALIDATION, "[]");
        ctx.put(KEY.PM_DECISION, "HOLD");
        ctx.put(KEY.PM_CONFIDENCE, "50");
        ctx.put(KEY.PM_REASONING, "异常: callLlmNode returned null");
        ctx.put(KEY.PM_POSITION, "0");
        ctx.put(KEY.PM_RISK, "");
        ctx.put(KEY.PM_EXIT_PLAN, "");
        ctx.put(KEY.PM_STOCKHOLDERS_PLAN, "");
    }
}
