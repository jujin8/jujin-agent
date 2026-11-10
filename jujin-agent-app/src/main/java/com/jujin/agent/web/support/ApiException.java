package com.jujin.agent.web.support;

/**
 * 业务层 HTTP 异常 — 携带状态码与用户可见消息。
 *
 * <p>由全局 {@code ErrorHandler} 链统一映射为 JSON 响应，handler 不应自行
 * {@code try/catch} 后输出错误体（历史缺陷：各 handler 自带 catch 泄漏
 * {@code e.getMessage()}，绕过统一错误处理）。
 */
public final class ApiException extends RuntimeException {

    private final int status;

    public ApiException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int status() {
        return status;
    }
}
