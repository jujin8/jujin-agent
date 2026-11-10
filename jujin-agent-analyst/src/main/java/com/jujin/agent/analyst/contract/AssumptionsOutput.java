package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.core.KEY;
import com.jujin.agent.analyst.core.NodeOutput;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:assumptions} 节点的类型安全写入契约。
 */
public final class AssumptionsOutput {

    private AssumptionsOutput() {}

    /** 写入假设评估结果到 FlowContext。 */
    public static void commit(FlowContext ctx, JsonObject llmResult) {
        String assumptions = NodeOutput.nv(llmResult, KEY.LLM_CRITICAL_ASSUMPTIONS, "");
        String risks = NodeOutput.nv(llmResult, KEY.LLM_ASSUMPTION_KEY_RISKS, "");
        String summary = NodeOutput.nv(llmResult, KEY.LLM_ASSUMPTION_SUMMARY, "");
        String quality = NodeOutput.nv(llmResult, KEY.LLM_ASSUMPTION_QUALITY, "adequate");
        ctx.put(KEY.ASSUMPTIONS, assumptions);
        ctx.put(KEY.ASSUMPTION_RISKS, risks);
        NodeOutput.put(ctx, "assumptions", summary, quality);
    }

    /** LLM 调用失败时的回退写入。 */
    public static void commitError(FlowContext ctx, String errorMsg) {
        ctx.put(KEY.ASSUMPTIONS, "");
        NodeOutput.put(ctx, "assumptions", "[假设提取] 失败", "neutral");
        ctx.put(KEY.ERROR_ASSUMPTIONS, errorMsg);
    }
}
