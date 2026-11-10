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

    /**
     * 一条用户补充已注入本轮上下文（{@code turn} 为注入时所在的轮）。
     *
     * <p>为什么由循环发而不是由投递方发：投递只代表"收到了"，
     * 而"模型这一次真的会看到它"只有循环知道。两件事必须在界面上分开，
     * 否则投递成功就会被当成已生效。
     */
    record SteerApplied(int turn, String steerId) implements AgentEvent {}

    /** 循环结束。 */
    record Finished(StopReason reason, int turns, int toolCalls, int toolFailures) implements AgentEvent {}
}
