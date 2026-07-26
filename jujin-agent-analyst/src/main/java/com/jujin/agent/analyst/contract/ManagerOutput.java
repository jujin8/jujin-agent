package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.KEY;
import com.jujin.agent.analyst.NodeOutput;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:manager} 节点的类型安全写入契约。
 */
public final class ManagerOutput {

    private ManagerOutput() {}

    /** 写入研报综合结果到 FlowContext。 */
    public static void commit(FlowContext ctx, JsonObject llmResult, String fallbackText) {
        String thesis = NodeOutput.nv(llmResult, KEY.LLM_THESIS, fallbackText);
        ctx.put(KEY.THESIS, thesis);
        if (llmResult.get(KEY.LLM_CONFLICTS) != null) {
            ctx.put(KEY.THESIS_CONFLICTS, llmResult.get(KEY.LLM_CONFLICTS).toString());
        }
        NodeOutput.put(ctx, "manager", thesis,
            NodeOutput.nv(llmResult, KEY.LLM_OVERALL_SENTIMENT, "neutral"));
    }

    /** LLM 调用失败时的回退写入。 */
    public static void commitError(FlowContext ctx, String errorMsg, String fallbackText) {
        ctx.put(KEY.THESIS, fallbackText);
        NodeOutput.put(ctx, "manager", fallbackText, "neutral");
        ctx.put(KEY.ERROR_MANAGER, errorMsg);
    }
}
