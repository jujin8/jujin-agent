package com.jujin.bff.port;

import com.jujin.bff.model.BffTopup;

import java.io.IOException;
import java.time.Instant;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/** 充值订单存储端口；accountId+idempotencyKey 唯一。 */
public interface BffTopupStorePort {
    public BffTopup create(String accountId, BigDecimal amount, String currency, String idempotencyKey,
                   String provider, String channel) throws IOException;

    /** 兼容旧调用：generic 渠道。 */
    default BffTopup create(String accountId, BigDecimal amount, String currency,
                            String idempotencyKey) throws IOException {
        return create(accountId, amount, currency, idempotencyKey, "generic", null);
    }

    /** 支付渠道返回 payUrl 后补写；幂等。 */
    public BffTopup attachPayUrl(String id, String payUrl) throws IOException;

    public Optional<BffTopup> find(String id);

    public BffTopup markPaid(String id, String providerRef) throws IOException;

    public BffTopup markFailed(String id) throws IOException;

    /** PAID -> REFUNDING，记录渠道 out_refund_no 与原始退款原因。 */
    BffTopup beginRefund(String id, String refundRef, String reason) throws IOException;

    /** 兼容旧调用：不记录退款原因。 */
    default BffTopup beginRefund(String id, String refundRef) throws IOException {
        return beginRefund(id, refundRef, "");
    }

    /** REFUNDING -> REFUNDED。 */
    BffTopup finishRefund(String id) throws IOException;

    /** 带 refundRef 围栏的完成：旧退款号的迟到回调不能完成新退款。 */
    default BffTopup finishRefund(String id, String refundRef) throws IOException {
        return finishRefund(id);
    }

    /** REFUNDING -> PAID，渠道退款失败；保留可重试状态。 */
    BffTopup resetRefund(String id) throws IOException;

    default BffTopup resetRefund(String id, String refundRef) throws IOException {
        return resetRefund(id);
    }

    Optional<BffTopup> findByRefundRef(String refundRef);

    record RefundDue(BffTopup topup, int attempts, int reissueAttempts) { }

    /** REFUNDING 且到下次状态回查时间的订单。 */
    List<RefundDue> refundsDue(Instant now, int limit);

    /** 状态回查/重发后安排下一次；attempts 用于退避，reissueAttempts 只累计自动重发次数。 */
    void markRefundChecked(String id, Instant nextAttemptAt, int attempts,
                           int reissueAttempts);

    /** 重发前累计自动重发次数（成功/失败也保留审计计数）。 */
    void markRefundReissueAttempt(String id, int reissueAttempts);

    public List<BffTopup> list(String accountId, int limit);
}
