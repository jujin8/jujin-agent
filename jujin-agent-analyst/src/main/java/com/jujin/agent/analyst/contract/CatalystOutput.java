package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.core.KEY;
import com.jujin.agent.analyst.core.NodeOutput;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:catalyst} 节点的类型安全写入契约。
 */
public final class CatalystOutput {

    private CatalystOutput() {}

    /** 写入催化事件结果到 FlowContext。 */
    public static void commit(FlowContext ctx, JsonObject llmResult) {
        String summary = NodeOutput.nv(llmResult, KEY.LLM_CATALYST_SUMMARY, "");
        NodeOutput.put(ctx, "catalyst", summary, "neutral");
        ctx.put(KEY.CATALYST_EVENTS,
            NodeOutput.nv(llmResult, KEY.LLM_CATALYST_IDENTIFIED, "[]"));
        ctx.put(KEY.CATALYST_NEAR_TERM_WATCH,
            NodeOutput.nv(llmResult, KEY.LLM_CATALYST_NEAR_TERM, ""));
    }

    /** LLM 调用失败时的回退写入。 */
    public static void commitError(FlowContext ctx, String errorMsg) {
        NodeOutput.put(ctx, "catalyst", "", "neutral");
        ctx.put(KEY.ERROR_CATALYST, errorMsg);
    }
}
