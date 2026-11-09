package com.jujin.agent.runtime;

/**
 * 循环内的可观察事件 —— 供 trace / TUI 进度 / 事件流复用。
 *
 * <p>先只定义 Phase 1 真正用得上的几类；事件协议版本由上层携带，本类不绑版本号。
 */
public sealed interface AgentEvent {

    /** 一轮开始（{@code turn} 从 1 计）。 */
    record TurnStarted(int turn) implements AgentEvent {}

    /** 模型给出响应：是否要求工具、要求几个。 */
    record ModelResponded(int turn, int toolCallCount, boolean hasText) implements AgentEvent {}

    /** 开始执行一个工具调用。 */
    record ToolStarted(int turn, String toolCallId, String toolName) implements AgentEvent {}

    /** 工具执行结束（成功或失败都发，{@code ok=false} 时带错误摘要）。 */
    record ToolFinished(int turn, String toolCallId, String toolName, boolean ok,
                        long elapsedMs, String error) implements AgentEvent {}

    /** 循环结束。 */
    record Finished(StopReason reason, int turns, int toolCalls, int toolFailures) implements AgentEvent {}
}
