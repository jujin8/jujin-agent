package com.jujin.agent.runtime.core;

import java.util.ArrayList;
import java.util.List;

/**
 * 模型的一次响应：内容块、工具调用、供应商停止原因与用量。
 *
 * <p>本类是 provider adapter（{@code LlmAgentModel} / {@code LlmStreamParser}）
 * 与 agent 循环之间的唯一模型响应类型。循环只消费 {@link #text()} 与
 * {@link #toolCalls()}；更细的思考、引用、停因和用量供上层事件与未来 UI 使用。
 */
public record AgentReply(List<AgentToolCall> toolCalls,
                         List<AgentContentBlock> blocks,
                         ModelStopReason modelStopReason,
                         ModelUsage usage) {

    public AgentReply {
        if (toolCalls == null) toolCalls = List.of();
        if (blocks == null) blocks = List.of();
        if (modelStopReason == null) modelStopReason = ModelStopReason.UNKNOWN;
        if (usage == null) usage = ModelUsage.empty();
    }

    /** 由文本块派生的纯正文；没有正文时为空串。 */
    public String text() {
        var out = new StringBuilder();
        for (var block : blocks) {
            if (block instanceof AgentContentBlock.Text t) out.append(t.text());
        }
        return out.toString();
    }

    /** 所有文本块的引用（按 URL 去重、保持块顺序）。 */
    public List<AgentCitation> citations() {
        var registry = new AgentCitationRegistry();
        for (var block : blocks) {
            if (block instanceof AgentContentBlock.Text t) registry.addAll(t.citations());
        }
        return registry.citations();
    }

    /** 是否要求执行工具。 */
    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }

    public static AgentReply finalText(String text) {
        return new AgentReply(List.of(),
            List.of(new AgentContentBlock.Text(text == null ? "" : text)),
            ModelStopReason.END_TURN, ModelUsage.empty());
    }

    public static AgentReply calls(AgentToolCall... calls) {
        return new AgentReply(List.of(calls), List.of(),
            ModelStopReason.TOOL_USE, ModelUsage.empty());
    }

    public static AgentToolCall call(String id, String name, java.util.Map<String, Object> args) {
        return new AgentToolCall(id, name, args);
    }

    /** 追加一个内容块，返回新的不可变回复。 */
    public AgentReply withBlock(AgentContentBlock block) {
        if (block == null) return this;
        var next = new ArrayList<>(blocks);
        next.add(block);
        return new AgentReply(toolCalls, List.copyOf(next), modelStopReason, usage);
    }
}
