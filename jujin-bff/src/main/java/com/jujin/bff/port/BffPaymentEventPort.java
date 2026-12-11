package com.jujin.bff.port;

/** 支付/退款回调事件幂等账本。 */
public interface BffPaymentEventPort {

    enum Claim { NEW, PROCESSED, IN_PROGRESS }

    Claim claim(String provider, String eventId, String eventType);

    void markProcessed(String provider, String eventId);

    /** 处理失败释放 claim，让渠道重试仍可处理。 */
    void release(String provider, String eventId);

    /** 清理已处理且早于 cutoff 的回调事件；只删 PROCESSED，保留处理中事件。 */
    int purgeProcessedBefore(java.time.Instant cutoff);
}
