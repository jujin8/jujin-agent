package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.core.KEY;
import com.jujin.agent.analyst.core.NodeOutput;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:trader} 节点的类型安全写入契约。
 *
 * <p>仅提交 {@code trade} 真正写出的 KEY。
 * 当 {@code trade} 提取到独立类时，本类一并迁移。
 */
public final class TraderOutput {

    private TraderOutput() {}

    /** 写入交易方案到 FlowContext。 */
    public static void commit(FlowContext ctx, String traderPlan, String bias) {
        ctx.put(KEY.TRADER_PLAN, traderPlan);
        NodeOutput.put(ctx, "trader", traderPlan, bias);
    }

    /** LLM 调用失败时的回退写入。 */
    public static void commitError(FlowContext ctx, String errorMsg) {
        ctx.put(KEY.TRADER_PLAN, errorMsg);
        NodeOutput.put(ctx, "trader", errorMsg, "neutral");
    }
}
