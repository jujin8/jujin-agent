package com.jujin.bff.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** 一轮 Agent 调用的账单；金额由 Agent 计量，BFF 只负责账户归属与状态。 */
public record BffBill(String id, String userId, String accountId, String sessionId, String turnId,
               BigDecimal amount, String currency, Status status,
               Instant createdAt, Instant settledAt,
               int attempts, Instant nextAttemptAt, String lastError) {
    public enum Status { PENDING, TIMEOUT, SETTLED, FAILED, REFUNDED }

    public Map<String, Object> toMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("userId", userId);
        m.put("accountId", accountId);
        m.put("sessionId", sessionId);
        m.put("turnId", turnId);
        m.put("amount", amount);
        m.put("currency", currency);
        m.put("status", status.name());
        m.put("createdAt", createdAt.toString());
        m.put("settledAt", settledAt == null ? null : settledAt.toString());
        m.put("attempts", attempts);
        m.put("nextAttemptAt", nextAttemptAt == null ? null : nextAttemptAt.toString());
        m.put("lastError", lastError == null ? "" : lastError);
        return m;
    }
}
