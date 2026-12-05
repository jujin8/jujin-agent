package com.jujin.bff;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/** 充值订单存储端口；accountId+idempotencyKey 唯一。 */
interface BffTopupStorePort {
    BffTopup create(String accountId, BigDecimal amount, String currency, String idempotencyKey)
            throws IOException;

    Optional<BffTopup> find(String id);

    BffTopup markPaid(String id, String providerRef) throws IOException;

    BffTopup markFailed(String id) throws IOException;

    List<BffTopup> list(String accountId, int limit);
}
