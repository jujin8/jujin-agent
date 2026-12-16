package com.jujin.bff.port;

import com.jujin.bff.model.BffBill;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 账单存储端口；sessionId+turnId 唯一，支持重试元数据。 */
public interface BffBillStorePort {

    /** 告警待投递行 + 已尝试次数。 */
    record AlertDue(BffBill bill, int attempts) { }

    public BffBill create(String userId, String accountId, String sessionId, String turnId,
                   BigDecimal amount, String currency) throws IOException;

    public Optional<BffBill> find(String sessionId, String turnId);

    public Optional<BffBill> findById(String id);

    public BffBill markRefunded(String id) throws IOException;

    public BffBill settle(String id) throws IOException;

    public BffBill settleWithAmount(String id, BigDecimal amount, String currency) throws IOException;

    public BffBill markFailed(String id) throws IOException;

    public BffBill retryLater(String id, String error, int maxAttempts, Instant nextAttemptAt)
            throws IOException;

    public List<BffBill> pending(String accountId);

    public List<BffBill> pendingDue(Instant now, int limit);

    public List<BffBill> pendingDue(String accountId, Instant now, int limit);

    public List<BffBill> list(String accountId, int limit);

    /** 超过时限仍未结算的 PENDING 账单。 */
    List<BffBill> timeoutDue(Instant cutoff, int limit);

    /** 标记 TIMEOUT 并排队告警（只更新仍为 PENDING 的行）。 */
    void markTimedOut(String id, String error);

    /** 到期可投递的 TIMEOUT 告警。 */
    List<AlertDue> alertDue(Instant now, int limit);

    /** 原子认领一条到期告警（PENDING/FAILED -> SENDING 且 attempts+1）；false = 已被其它副本认领。 */
    default boolean claimAlert(String id) {
        return true;
    }

    void markAlertSent(String id);
    void markAlertFailed(String id, String error, Instant nextAttemptAt, int attempts);
    void markAlertDisabled(String id, String detail);
}
