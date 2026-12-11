package com.jujin.bff.billing;

/** 支付渠道业务错误：status + 稳定 code，不向客户端泄漏 SDK 异常栈。 */
public final class BffPaymentException extends RuntimeException {
    private final int status;
    private final String code;

    public BffPaymentException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() { return status; }
    public String code() { return code; }
}
