package com.jujin.bff.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** 账户钱包快照；金额单位由 currency 决定，当前固定 CNY。 */
public record BffWallet(String accountId, String currency, BigDecimal balance, Instant updatedAt) {
    public Map<String, Object> toMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("accountId", accountId);
        m.put("currency", currency);
        m.put("balance", balance);
        m.put("updatedAt", updatedAt == null ? null : updatedAt.toString());
        return m;
    }
}
