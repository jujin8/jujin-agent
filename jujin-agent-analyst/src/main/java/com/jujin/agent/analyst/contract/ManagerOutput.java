package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.core.KEY;
import com.jujin.agent.analyst.llm.LlmClientDefault;
import com.jujin.agent.analyst.core.NodeOutput;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:manager} 节点的类型安全写入契约。
 */
public final class ManagerOutput {

    private ManagerOutput() {}

    /** 写入研报综合结果到 FlowContext。 */
    public static void commit(FlowContext ctx, JsonObject llmResult) {
        String thesis = NodeOutput.nv(llmResult, KEY.LLM_THESIS, null);
        boolean contractDegraded = false;
        if (thesis == null) {
            // 工具多轮后端偶发返回散文 — LlmClientDefault 以 reply 包装真实
            // 综合内容，优先回退它（内容可用）；同时留降级锚点（契约已破）。
            thesis = NodeOutput.nv(llmResult, LlmClientDefault.REPLY_KEY, null);
            contractDegraded = thesis != null;
        }
        if (thesis == null) {
            // 彻底无契约内容 — 显式失败。旧实现回退写整个合成输入文本
            // （prompt 回声被下游当"投资论点"消费，且 gate 计完整）。
            commitError(ctx, "LLM 响应缺少 " + KEY.LLM_THESIS + "（JSON 未解析或字段漂移）");
            return;
        }
        ctx.put(KEY.THESIS, thesis);
        if (llmResult.get(KEY.LLM_CONFLICTS) != null) {
            ctx.put(KEY.THESIS_CONFLICTS, llmResult.get(KEY.LLM_CONFLICTS).toString());
        }
        if (contractDegraded) {
            ctx.put(KEY.ERROR_MANAGER, "llm_thesis 缺失，回退 reply 文本");
        }
        NodeOutput.put(ctx, "manager", thesis,
            NodeOutput.nv(llmResult, KEY.LLM_OVERALL_SENTIMENT, "neutral"));
    }

    /** LLM 调用失败/契约破损的显式回退：短哨兵文本入库 + error 锚点。 */
    public static void commitError(FlowContext ctx, String errorMsg) {
        String thesis = "论点生成失败: " + errorMsg;
        ctx.put(KEY.THESIS, thesis);
        NodeOutput.put(ctx, "manager", thesis, "neutral");
        ctx.put(KEY.ERROR_MANAGER, errorMsg);
    }
}
