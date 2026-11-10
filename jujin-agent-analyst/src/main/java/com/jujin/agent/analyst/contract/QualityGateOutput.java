package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.core.KEY;
import com.jujin.agent.analyst.core.NodeOutput;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:quality_gate} 节点的类型安全写入契约。
 */
public final class QualityGateOutput {

    private QualityGateOutput() {}

    /** 写入质量门控结果到 FlowContext。 */
    public static void commit(FlowContext ctx, String summary, int failCount,
                               int totalAnalysts, long totalChars) {
        ctx.put(KEY.QUALITY_SUMMARY, summary);
        ctx.put(KEY.QUALITY_FAILURE_COUNT, failCount);
        String sentiment = failCount == 0 ? "bullish"
            : failCount <= 2 ? "neutral" : "bearish";
        NodeOutput.put(ctx, "quality_gate",
            (totalAnalysts - failCount) + "/" + totalAnalysts + " 通过, " + totalChars + " chars",
            sentiment);
    }

    /** 异常时的回退写入。 */
    public static void commitError(FlowContext ctx, String errorMsg) {
        NodeOutput.put(ctx, "quality_gate", "质量门控异常: " + errorMsg, "neutral");
        ctx.put(KEY.ERROR_QUALITY_GATE, errorMsg);
    }
}
