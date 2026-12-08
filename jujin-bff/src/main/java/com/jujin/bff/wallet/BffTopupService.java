package com.jujin.bff.wallet;

import com.jujin.bff.model.BffTopup;
import com.jujin.bff.port.BffWalletStorePort;
import com.jujin.bff.port.BffTopupStorePort;

import java.io.IOException;
import java.math.BigDecimal;

/** 充值订单与钱包入账；只有验签回调可以推进 PAID。 */
public final class BffTopupService {

    private final BffTopupStorePort topups;
    private final BffWalletStorePort wallets;

    public BffTopupService(BffTopupStorePort topups, BffWalletStorePort wallets) {
        this.topups = topups;
        this.wallets = wallets;
    }

    public BffTopup create(String accountId, BigDecimal amount, String idempotencyKey)
            throws IOException {
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("充值金额必须大于 0");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("缺少 idempotencyKey");
        }
        return topups.create(accountId, amount, "CNY", idempotencyKey.strip());
    }

    public BffTopup markPaid(String topupId, String providerRef) throws IOException {
        var topup = topups.find(topupId)
            .orElseThrow(() -> new IllegalArgumentException("充值订单不存在: " + topupId));
        if (topup.status() == BffTopup.Status.PAID) return topup;
        wallets.credit(topup.accountId(), topup.amount(), "topup:" + topup.id());
        return topups.markPaid(topup.id(), providerRef == null ? "" : providerRef);
    }

    public BffTopup markFailed(String topupId) throws IOException {
        return topups.markFailed(topupId);
    }

    public java.util.List<BffTopup> list(String accountId, int limit) {
        return topups.list(accountId, limit);
    }
}
