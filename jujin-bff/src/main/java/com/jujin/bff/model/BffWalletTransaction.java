package com.jujin.bff.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** 钱包流水；reference 是幂等键（例如 turnId）。 */
public record BffWalletTransaction(String id, String accountId, String type, BigDecimal amount,
                            String currency, BigDecimal balanceAfter, String reference,
                            Instant createdAt) {
    public Map<String, Object> toMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("accountId", accountId);
        m.put("type", type);
        m.put("amount", amount);
        m.put("currency", currency);
        m.put("balanceAfter", balanceAfter);
        m.put("reference", reference);
        m.put("createdAt", createdAt.toString());
        return m;
    }
}
