package com.jujin.bff.port;

/** 支付/退款回调事件幂等账本。 */
public interface BffPaymentEventPort {

    enum Claim { NEW, PROCESSED, IN_PROGRESS }

    /** claim 结果与本次持有凭据；token 用于释放时确认仍是自己持有的 claim。 */
    record ClaimResult(Claim claim, String token) {
        public ClaimResult {
            token = claim == Claim.NEW ? token : null;
        }
    }

    ClaimResult claim(String provider, String eventId, String eventType);

    /**
     * 标记事件已处理；只有 token 仍持有该事件的 CLAIMED 时才生效。
     *
     * <p>超过接管窗口被新请求接管后，旧请求的迟到 markProcessed 不能把新请求的
     * CLAIMED 覆盖成 PROCESSED（否则新请求的 release/处理状态会被篡改）。
     *
     * @return true 表示本次确实持有所 claim 的事件并完成标记
     */
    boolean markProcessed(String provider, String eventId, String token);

    /**
     * 处理失败释放 claim，让渠道重试仍可处理。
     *
     * <p>只释放 token 仍匹配的 CLAIMED：超过接管窗口被新请求接管后，
     * 旧请求的 release 不能删掉新请求的 claim。
     */
    void release(String provider, String eventId, String token);

    /**
     * 把已处理且早于 cutoff 的回调事件从运行账本移入永久归档表；只移动 PROCESSED，
     * 保留处理中事件。归档后的 eventId 仍被 {@link #claim} 识别为 PROCESSED，
     * 因此超过保留期的极晚重试也不会被当成新事件重新处理。
     *
     * @return 从运行账本移出的行数
     */
    int archiveProcessedBefore(java.time.Instant cutoff);

    /**
     * 清理崩溃残留的 CLAIMED（received_at 早于 cutoff）。
     *
     * <p>claim 本身有接管窗口（默认 5 分钟，可用 BFF_PAYMENT_EVENT_CLAIM_TTL_SECONDS
     * 配置）；这里是更长期（默认 7 天）的兜底清理，避免渠道再也不会重试的事件永久占账本。
     */
    int purgeStaleClaimsBefore(java.time.Instant cutoff);
}
