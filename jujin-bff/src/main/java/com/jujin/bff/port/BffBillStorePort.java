package com.jujin.bff.port;

import com.jujin.bff.model.BffBill;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 账单存储端口；sessionId+turnId 唯一，支持重试元数据。 */
public interface BffBillStorePort {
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
}
