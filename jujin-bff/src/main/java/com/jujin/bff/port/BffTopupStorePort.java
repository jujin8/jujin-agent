package com.jujin.bff.port;

import com.jujin.bff.model.BffTopup;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/** 充值订单存储端口；accountId+idempotencyKey 唯一。 */
public interface BffTopupStorePort {
    public BffTopup create(String accountId, BigDecimal amount, String currency, String idempotencyKey)
            throws IOException;

    public Optional<BffTopup> find(String id);

    public BffTopup markPaid(String id, String providerRef) throws IOException;

    public BffTopup markFailed(String id) throws IOException;

    public List<BffTopup> list(String accountId, int limit);
}
