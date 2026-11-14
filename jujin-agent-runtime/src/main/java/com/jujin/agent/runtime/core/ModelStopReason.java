package com.jujin.agent.runtime.core;

/** 模型这一次响应为什么停止；不要与循环级 {@link StopReason} 混用。 */
public enum ModelStopReason {
    END_TURN,
    MAX_TOKENS,
    TOOL_USE,
    REFUSAL,
    UNKNOWN;

    /**
     * 统一的 provider finish_reason 映射。
     *
     * <p>规则刻意固定为：
     * <ul>
     *   <li>{@code length/max_tokens} → {@link #MAX_TOKENS}（截断优先，不被 tool_calls 掩盖）</li>
     *   <li>{@code tool_calls/tool_use} → {@link #TOOL_USE}</li>
     *   <li>{@code stop/end_turn} → 无工具调用为 {@link #END_TURN}；带工具调用则为
     *       {@link #TOOL_USE}（容错非标准上游）</li>
     *   <li>缺 finish_reason：有工具调用为 {@link #TOOL_USE}，否则 {@link #UNKNOWN}</li>
     * </ul>
     */
    public static ModelStopReason from(String finishReason, boolean hasToolCalls) {
        if (finishReason == null || finishReason.isBlank()) {
            return hasToolCalls ? TOOL_USE : UNKNOWN;
        }
        return switch (finishReason) {
            case "length", "max_tokens" -> MAX_TOKENS;
            case "tool_calls", "tool_use" -> TOOL_USE;
            case "stop", "end_turn" -> hasToolCalls ? TOOL_USE : END_TURN;
            case "content_filter", "refusal" -> REFUSAL;
            default -> UNKNOWN;
        };
    }
}
