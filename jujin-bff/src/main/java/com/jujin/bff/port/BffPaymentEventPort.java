package com.jujin.bff.port;

/** 支付/退款回调事件幂等账本。 */
public interface BffPaymentEventPort {

    enum Claim { NEW, PROCESSED, IN_PROGRESS }

    Claim claim(String provider, String eventId, String eventType);

    void markProcessed(String provider, String eventId);

    /** 处理失败释放 claim，让渠道重试仍可处理。 */
    void release(String provider, String eventId);
}
