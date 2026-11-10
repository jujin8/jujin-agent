package com.jujin.agent.runtime.core;

import java.util.List;
import java.util.Map;

/**
 * 模型的一次响应：要么带若干工具调用，要么给最终文本（也可能两者都有）。
 *
 * <p>{@link ToolCall#id()} 由模型给出，回灌结果时原样带回 —— 这是并行多工具调用
 * 能正确对齐的唯一凭据（一次响应里可能同时要求调 3 个工具）。
 */
public record AgentTurn(List<ToolCall> toolCalls, String text) {

    public record ToolCall(String id, String name, Map<String, Object> args) {
        public ToolCall {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("toolCall.name 不得为空");
            if (args == null) args = Map.of();
            if (id == null || id.isBlank()) id = name;   // 容错：有些模型不给 id
        }
    }

    public AgentTurn {
        if (toolCalls == null) toolCalls = List.of();
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }

    public static AgentTurn finalText(String text) {
        return new AgentTurn(List.of(), text);
    }

    public static AgentTurn calls(ToolCall... calls) {
        return new AgentTurn(List.of(calls), null);
    }

    public static ToolCall call(String id, String name, Map<String, Object> args) {
        return new ToolCall(id, name, args);
    }
}
