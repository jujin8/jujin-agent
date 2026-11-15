package com.jujin.agent.runtime.event;

/**
 * BFF → Agent 流式聊天协议 v1 的稳定常量。
 *
 * <p>契约正文在 {@code docs/bff-agent-chat-contract.md}。这里只放**线上字符串**，
 * 不放 HTTP handler：runtime 不认识 Web 层，只保证协议名不会在实现里各写一份。
 *
 * <p>V1 是单请求 SSE：{@code POST /internal/v1/chat/stream} → 事件流 →
 * {@code turn_end} 或 {@code error}。没有断线恢复，没有 {@code [DONE]}。
 */
public final class ChatStreamProtocol {

    /** 协议版本；请求头与事件信封共用。 */
    public static final int VERSION = 1;

    /** BFF 与 Agent 协商协议版本的请求/响应头。 */
    public static final String VERSION_HEADER = "X-Agent-Protocol";

    /** 请求 id 头；BFF 生成，Agent 回显并写日志。 */
    public static final String REQUEST_ID_HEADER = "X-Request-Id";

    /** 未实现的占位错误码；流式 handler 落地前返回 501。 */
    public static final String NOT_IMPLEMENTED = "NOT_IMPLEMENTED";

    private ChatStreamProtocol() {
    }
}
