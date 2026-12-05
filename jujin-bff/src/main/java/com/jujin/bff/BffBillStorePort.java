package com.jujin.bff;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 账单存储端口；sessionId+turnId 唯一，支持重试元数据。 */
interface BffBillStorePort {
    BffBill create(String userId, String accountId, String sessionId, String turnId,
                   BigDecimal amount, String currency) throws IOException;

    Optional<BffBill> find(String sessionId, String turnId);

    Optional<BffBill> findById(String id);

    BffBill markRefunded(String id) throws IOException;

    BffBill settle(String id) throws IOException;

    BffBill settleWithAmount(String id, BigDecimal amount, String currency) throws IOException;

    BffBill markFailed(String id) throws IOException;

    BffBill retryLater(String id, String error, int maxAttempts, Instant nextAttemptAt)
            throws IOException;

    List<BffBill> pending(String accountId);

    List<BffBill> pendingDue(Instant now, int limit);

    List<BffBill> pendingDue(String accountId, Instant now, int limit);

    List<BffBill> list(String accountId, int limit);
}
