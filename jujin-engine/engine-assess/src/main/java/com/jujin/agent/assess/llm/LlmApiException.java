package com.jujin.agent.assess.llm;

import java.io.IOException;

/**
 * LLM 调用失败的结构化分类。
 *
 * <p>循环/分析师需要区分“key 无效”“余额不足”“限流”“协议错误”“断流”，
 * 而不是把一切都变成一句 IOException。它仍是 IOException 的子类，现有上层
 * 的兜底不受影响。
 */
public class LlmApiException extends IOException {

    public enum Kind {
        /** 非 2xx HTTP 响应。 */
        HTTP,
        /** 流中错误帧或流在完成前异常结束。 */
        STREAM,
        /** 请求没有到达服务端（网络、超时、连接重置）。 */
        NETWORK,
        /** 已收到部分内容后中断；不能自动重放。 */
        INTERRUPTED,
        /** 响应不符合协议（空 body、非 JSON、缺 choices/message）。 */
        PROTOCOL
    }

    private final Kind kind;
    private final int status;
    private final boolean retryable;
    private final Long retryAfterMs;

    public LlmApiException(Kind kind, int status, String message,
                           boolean retryable, Long retryAfterMs, Throwable cause) {
        super(message, cause);
        this.kind = kind == null ? Kind.NETWORK : kind;
        this.status = status;
        this.retryable = retryable;
        this.retryAfterMs = retryAfterMs;
    }

    public Kind kind() {
        return kind;
    }

    /** HTTP 状态码；0 表示没有 HTTP 响应。 */
    public int status() {
        return status;
    }

    /** 是否值得在同一请求层重试/换备份网关。 */
    public boolean retryable() {
        return retryable;
    }

    /** Retry-After（毫秒），没有则为 null。 */
    public Long retryAfterMs() {
        return retryAfterMs;
    }

    public static LlmApiException http(int status, String body) {
        String detail = body == null ? "" : body.substring(0, Math.min(500, body.length()));
        String message = "LLM API error " + status + (detail.isBlank() ? "" : ": " + detail);
        return new LlmApiException(Kind.HTTP, status, message, retryableStatus(status), null, null);
    }

    public static LlmApiException network(String message, Throwable cause) {
        return new LlmApiException(Kind.NETWORK, 0, message, true, null, cause);
    }

    public static LlmApiException protocol(String message) {
        return new LlmApiException(Kind.PROTOCOL, 0, message, false, null, null);
    }

    /** 流式端点返回了非 SSE 内容；上层可据此退回非流式一次。 */
    public static LlmApiException stream(String message) {
        return new LlmApiException(Kind.STREAM, 0, message, false, null, null);
    }

    public static LlmApiException interrupted(String message, Throwable cause) {
        return new LlmApiException(Kind.INTERRUPTED, 0, message, false, null, cause);
    }

    private static boolean retryableStatus(int status) {
        return status == 429 || status >= 500;
    }
}
