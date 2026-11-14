package com.jujin.agent.runtime.core;

/** 模型这一次响应为什么停止；不要与循环级 {@link StopReason} 混用。 */
public enum ModelStopReason {
    END_TURN,
    MAX_TOKENS,
    TOOL_USE,
    REFUSAL,
    UNKNOWN
}
