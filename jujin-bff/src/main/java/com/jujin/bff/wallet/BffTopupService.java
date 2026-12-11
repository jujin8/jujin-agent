package com.jujin.bff.wallet;

import com.jujin.bff.billing.BffPaymentException;
import com.jujin.bff.billing.payment.BffPaymentProvider;
import com.jujin.bff.billing.payment.BffPaymentProviderRegistry;
import com.jujin.bff.model.BffTopup;
import com.jujin.bff.port.BffTopupStorePort;
import com.jujin.bff.port.BffWalletStorePort;

import java.io.IOException;
import java.math.BigDecimal;

/** 充值订单与钱包入账；只有验签回调可以推进 PAID。 */
public final class BffTopupService {

    private final BffTopupStorePort topups;
    private final BffWalletStorePort wallets;
    private final BffPaymentProviderRegistry providers;

    public BffTopupService(BffTopupStorePort topups, BffWalletStorePort wallets) {
        this(topups, wallets, null);
    }

    public BffTopupService(BffTopupStorePort topups, BffWalletStorePort wallets,
                           BffPaymentProviderRegistry providers) {
        this.topups = topups;
        this.wallets = wallets;
        this.providers = providers;
    }

    public BffTopup create(String accountId, BigDecimal amount, String idempotencyKey)
            throws IOException {
        return create(accountId, amount, idempotencyKey, "generic", null);
    }

    public BffTopup create(String accountId, BigDecimal amount, String idempotencyKey,
                           String provider, String channel) throws IOException {
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("充值金额必须大于 0");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("缺少 idempotencyKey");
        }
        String p = provider == null || provider.isBlank()
            ? "generic" : provider.strip().toLowerCase(java.util.Locale.ROOT);
        BffPaymentProvider gateway = null;
        if (!"generic".equals(p)) {
            if (providers == null) {
                throw new BffPaymentException(503, "PAYMENT_PROVIDER_UNAVAILABLE",
                    "支付渠道未装配");
            }
            gateway = providers.enabled(p).orElseThrow(() ->
                new BffPaymentException(503, p.toUpperCase(java.util.Locale.ROOT) + "_PAY_DISABLED",
                    p + " 支付未配置"));
        }
        var topup = topups.create(accountId, amount, "CNY", idempotencyKey.strip(), p, channel);
        if (gateway != null && topup.payUrl() == null) {
            BffPaymentProvider.PayLink link = gateway.create(topup.id(), amount, "Jujin token topup");
            if (link == null || link.url() == null || link.url().isBlank()) {
                throw new BffPaymentException(502, "PAYMENT_LINK_FAILED", "支付渠道未返回支付链接");
            }
            topup = topups.attachPayUrl(topup.id(), link.url());
        }
        return topup;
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
