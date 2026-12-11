package com.jujin.bff.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** 充值订单；公开接口只创建 PENDING，资金到账由签名回调推进。 */
public record BffTopup(String id, String accountId, String provider, String channel,
                BigDecimal amount, String currency, Status status, String idempotencyKey,
                String providerRef, String payUrl, Instant createdAt, Instant paidAt) {
    public enum Status { PENDING, PAID, FAILED, CANCELLED }

    public Map<String, Object> toMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("accountId", accountId);
        m.put("provider", provider == null ? "generic" : provider);
        m.put("channel", channel);
        m.put("amount", amount);
        m.put("currency", currency);
        m.put("status", status.name());
        m.put("idempotencyKey", idempotencyKey);
        m.put("providerRef", providerRef == null ? null : providerRef);
        m.put("payUrl", payUrl == null ? null : payUrl);
        m.put("createdAt", createdAt.toString());
        m.put("paidAt", paidAt == null ? null : paidAt.toString());
        return m;
    }
}
