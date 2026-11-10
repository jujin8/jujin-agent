package com.jujin.agent.runtime.core;

import java.util.List;

/**
 * 循环里的一条消息。
 *
 * <p>刻意做成**最小**形态（role / text / 可选的 tool 关联），而不是绑定某个厂商的
 * chat 协议：runtime 不认识 HTTP、不认识 JSON 细节，只表达"谁在说话、说了什么"。
 * 具体协议由 {@link AgentModel} 的实现去翻译。
 */
public record AgentMessage(Role role, String text, String toolCallId, String toolName,
                           List<AgentTurn.ToolCall> toolCalls) {

    public enum Role {
        /** 用户输入。 */
        USER,
        /** 模型输出（可能带 tool_calls，文本可能为空）。 */
        ASSISTANT,
        /** 工具结果回灌。 */
        TOOL
    }

    public AgentMessage {
        if (toolCalls == null) toolCalls = List.of();
    }

    public static AgentMessage user(String text) {
        return new AgentMessage(Role.USER, text, null, null, List.of());
    }

    public static AgentMessage assistant(String text) {
        return new AgentMessage(Role.ASSISTANT, text, null, null, List.of());
    }

    /**
     * assistant 消息 —— **必须携带它发起的 tool_calls**。
     *
     * <p>OpenAI 兼容协议要求 {@code assistant.tool_calls} 出现在对应的 {@code tool} 结果之前；
     * 只回灌 tool 结果而不带这条 assistant 消息，下一次请求会被上游判为非法
     * （"tool message without preceding tool_calls"）。这是把循环从客户端搬到
     * 上层后最容易漏的一处 —— 客户端时代它由客户端自己维护 raw 消息，现在历史由
     * {@link AgentLoop} 维护，就必须在消息模型里表达出来。
     */
    public static AgentMessage assistant(String text, List<AgentTurn.ToolCall> toolCalls) {
        return new AgentMessage(Role.ASSISTANT, text, null, null,
            toolCalls == null ? List.of() : List.copyOf(toolCalls));
    }

    /** 工具结果 —— 必须带 {@code toolCallId}，否则模型无法把它对回自己发起的调用。 */
    public static AgentMessage tool(String toolCallId, String toolName, String text) {
        if (toolCallId == null || toolCallId.isBlank()) {
            throw new IllegalArgumentException("tool 消息必须带 toolCallId");
        }
        return new AgentMessage(Role.TOOL, text, toolCallId, toolName, List.of());
    }
}
