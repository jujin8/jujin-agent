package com.jujin.agent.runtime.core;

import java.util.Map;

/**
 * 模型要求执行的一次工具调用。
 *
 * <p>它是模型回复（{@link AgentReply}）与会话 transcript（{@link AgentMessage}）共享的
 * 最小对齐凭据；{@code id} 必须原样带回工具结果，否则并行调用无法对齐。
 */
public record AgentToolCall(String id, String name, Map<String, Object> args) {

    public AgentToolCall {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("toolCall.name 不得为空");
        }
        if (args == null) args = Map.of();
        if (id == null || id.isBlank()) id = name;   // 容错：有些模型不给 id
    }
}
