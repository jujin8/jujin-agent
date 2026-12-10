package com.jujin.agent.runtime.core;

import java.util.List;
import java.util.Map;

/**
 * 循环内的可观察事件 —— 供 trace / TUI 进度 / 事件流复用。
 *
 * <p>先只定义 Phase 1 真正用得上的几类；事件协议版本由上层携带，本类不绑版本号。
 */
public sealed interface AgentEvent {

    /** 一轮开始（{@code turn} 从 1 计）。 */
    record TurnStarted(int turn) implements AgentEvent {}

    /** 模型给出响应：是否要求工具、要求几个、带回了哪些引用。 */
    record ModelResponded(int turn, int toolCallCount, boolean hasText,
                          List<AgentCitation> citations) implements AgentEvent {
        public ModelResponded {
            citations = citations == null ? List.of() : List.copyOf(citations);
        }
    }

    /**
     * 本轮先前已经流出的正文作废。
     *
     * <p>只在"回答缺证据、循环强制补一轮工具后重写结论"时发：那段文字已经推给客户端，
     * 但它引用的是上一轮上下文里的数字，不能作为最终答案留在界面上。客户端收到后
     * 应清空当前气泡正文，继续接收后续 delta；不清空就会出现两段并列的结论。
     */
    record AnswerRetracted(int turn, String reason) implements AgentEvent {}

    /** 开始执行一个工具调用。 */
    record ToolStarted(int turn, String toolCallId, String toolName) implements AgentEvent {}

    /**
     * 工具执行结束（成功或失败都发，{@code ok=false} 时带错误摘要）。
     *
     * <p>{@code status} 把"失败"拆细：PARTIAL 是部分成功、NEEDS_APPROVAL/DENIED 是没执行；
     * {@code ok} 保持旧语义（是否算完成），{@code succeeded/failed} 是子操作计数。
     */
    record ToolFinished(int turn, String toolCallId, String toolName, boolean ok,
                        long elapsedMs, String error, ToolStatus status,
                        int succeeded, int failed) implements AgentEvent {}

    /**
     * 一条用户补充已注入本轮上下文（{@code turn} 为注入时所在的轮）。
     *
     * <p>为什么由循环发而不是由投递方发：投递只代表"收到了"，
     * 而"模型这一次真的会看到它"只有循环知道。两件事必须在界面上分开，
     * 否则投递成功就会被当成已生效。
     */
    record SteerApplied(int turn, String steerId) implements AgentEvent {}

    /**
     * 本轮上下文被压缩过（只影响送给模型的视图，不改事件流）。
     *
     * <p>为什么必须发事件：压缩一次的后果是"模型看不见中间那段了"，
     * 这是排查"它为什么忘了"的唯一线索；悄悄压掉等于把线索抹了。
     */
    record ContextCompressed(int turn, int before, int after, int foldedTools,
                             int foldedTurns, int compressedTurns, int stage) implements AgentEvent {}

    /**
     * 一次工具调用的**跨轮台账记录** —— 只含摘要和 evidenceId，原文只落会话事件流，
     * 由 {@code get_tool_evidence} 按需展开。
     */
    record ToolLedgerEvent(int turn, String evidenceId, String toolCallId, String toolName,
                           Map<String, Object> args, ToolStatus status, String summary,
                           String text, ToolFreshness freshness) implements AgentEvent {}

    /** 循环结束。 */
    record Finished(StopReason reason, int turns, int toolCalls, int toolFailures) implements AgentEvent {}
}
