package com.jujin.bff;

import com.jujin.bff.billing.payment.BffPaymentProvider;
import com.jujin.bff.billing.payment.BffPaymentProviderRegistry;
import com.jujin.bff.model.BffTopup;
import com.jujin.bff.model.BffWallet;
import com.jujin.bff.model.BffWalletTransaction;
import com.jujin.bff.port.BffAtomicRefundStore;
import com.jujin.bff.port.BffTopupStorePort;
import com.jujin.bff.port.BffWalletStorePort;
import com.jujin.bff.wallet.BffTopupService;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** 充值退款并发归属与幂等支付链接（不依赖 PostgreSQL 的服务层回归）。 */
class BffTopupRefundOwnershipTest {

    @Test
    void refundDoesNotCallGatewayAgainWhenAnotherRequestAlreadyStartedRefund() throws Exception {
        var store = new FakeTopupStore();
        var topup = store.create("acct", new BigDecimal("5.00"), "CNY", "idem-refund",
            "wechat", "native");
        store.markPaid(topup.id(), "pay-1");
        // 模拟竞态：本次请求读到 PAID 快照之后、调用 beginRefund 之前，另一个请求已开启退款。
        store.onPaidFind = () -> store.forceRefunding(topup.id(), "refund_other", "first");
        var provider = new CountingProvider("wechat");
        var service = new BffTopupService(store, new FakeWallet(),
            new BffPaymentProviderRegistry(List.of(provider)));

        var result = service.refund("acct", topup.id(), "second");

        assertEquals(BffTopup.Status.REFUNDING, result.status());
        assertEquals("refund_other", result.refundRef());
        assertEquals(0, provider.refundCalls,
            "已有退款进行中时，本次请求不能拿新的 refundRef 再调一次渠道退款");
    }

    @Test
    void idempotentCreateBuildsPayLinkFromPersistedOrderAmount() throws Exception {
        var store = new FakeTopupStore();
        var existing = store.create("acct", new BigDecimal("5.00"), "CNY", "idem-pay",
            "wechat", "native");
        var provider = new CountingProvider("wechat");
        var service = new BffTopupService(store, new FakeWallet(),
            new BffPaymentProviderRegistry(List.of(provider)));

        var result = service.create("acct", new BigDecimal("99.00"), "idem-pay",
            "wechat", "native");

        assertEquals(existing.id(), result.id());
        assertNotNull(result.payUrl());
        assertEquals(0, new BigDecimal("5.00").compareTo(provider.lastCreateAmount),
            "幂等重试生成支付链接必须使用已落库订单金额，而不是本次请求金额");
    }

    private static final class CountingProvider implements BffPaymentProvider {
        private final String id;
        int createCalls;
        int refundCalls;
        BigDecimal lastCreateAmount;

        CountingProvider(String id) { this.id = id; }

        @Override public String id() { return id; }
        @Override public boolean enabled() { return true; }
        @Override public PayLink create(String orderId, BigDecimal amount, String description) {
            createCalls++;
            lastCreateAmount = amount;
            return new PayLink("QR", "https://pay.example/" + orderId, "");
        }
        @Override public Notification verify(Map<String, String> headers, String body,
                                             Map<String, String> form) {
            return new Notification("e", "o", "SUCCESS", BigDecimal.ONE, body);
        }
        @Override public RefundResult refund(String orderId, String refundId, BigDecimal amount,
                                             String reason) {
            refundCalls++;
            return new RefundResult(refundId, "SUCCESS", "");
        }
        @Override public RefundResult queryRefund(String refundId) {
            return new RefundResult(refundId, "PROCESSING", "");
        }
        @Override public RefundNotification verifyRefund(Map<String, String> headers, String body,
                                                         Map<String, String> form) {
            return new RefundNotification("e", "r", "SUCCESS", body);
        }
        @Override public String billUrl(LocalDate date) { return null; }
    }

    private static final class FakeWallet implements BffWalletStorePort {
        private final Map<String, BigDecimal> balances = new LinkedHashMap<>();

        @Override public BffWallet wallet(String accountId) {
            return new BffWallet(accountId, "CNY",
                balances.getOrDefault(accountId, BigDecimal.ZERO), Instant.now());
        }
        @Override public BffWalletTransaction credit(String accountId, BigDecimal amount,
                                                     String reference) {
            var next = balances.getOrDefault(accountId, BigDecimal.ZERO).add(amount);
            balances.put(accountId, next);
            return new BffWalletTransaction("wt", accountId, "CREDIT", amount, "CNY", next,
                reference, Instant.now());
        }
        @Override public BffWalletTransaction debit(String accountId, BigDecimal amount,
                                                    String reference) {
            var next = balances.getOrDefault(accountId, BigDecimal.ZERO).subtract(amount);
            balances.put(accountId, next);
            return new BffWalletTransaction("wt", accountId, "DEBIT", amount, "CNY", next,
                reference, Instant.now());
        }
        @Override public List<BffWalletTransaction> transactions(String accountId, int limit) {
            return List.of();
        }
    }

    private static final class FakeTopupStore implements BffTopupStorePort, BffAtomicRefundStore {
        private final Map<String, BffTopup> byId = new LinkedHashMap<>();
        private final Map<String, String> byIdem = new LinkedHashMap<>();
        private int seq;
        Runnable onPaidFind;

        void forceRefunding(String id, String refundRef, String reason) {
            var t = byId.get(id);
            if (t != null) {
                byId.put(id, new BffTopup(t.id(), t.accountId(), t.provider(), t.channel(),
                    t.amount(), t.currency(), BffTopup.Status.REFUNDING, t.idempotencyKey(),
                    t.providerRef(), t.payUrl(), refundRef, null, t.createdAt(), t.paidAt(),
                    reason, 0));
            }
        }

        @Override public BffTopup create(String accountId, BigDecimal amount, String currency,
                                         String idempotencyKey, String provider, String channel) {
            var key = accountId + "|" + idempotencyKey;
            if (byIdem.containsKey(key)) return byId.get(byIdem.get(key));
            var id = "topup_" + (++seq);
            var t = new BffTopup(id, accountId, provider, channel, amount, currency,
                BffTopup.Status.PENDING, idempotencyKey, null, null, null, null,
                Instant.now(), null, "", 0);
            byId.put(id, t);
            byIdem.put(key, id);
            return t;
        }
        @Override public BffTopup attachPayUrl(String id, String payUrl) {
            var t = byId.get(id);
            assertNotNull(t);
            var next = new BffTopup(t.id(), t.accountId(), t.provider(), t.channel(), t.amount(),
                t.currency(), t.status(), t.idempotencyKey(), t.providerRef(), payUrl,
                t.refundRef(), t.refundedAt(), t.createdAt(), t.paidAt(), t.refundReason(),
                t.refundReissueAttempts());
            byId.put(id, next);
            return next;
        }
        @Override public Optional<BffTopup> find(String id) {
            var found = Optional.ofNullable(byId.get(id));
            var hook = onPaidFind;
            if (hook != null && found.isPresent()
                    && found.get().status() == BffTopup.Status.PAID) {
                onPaidFind = null;
                hook.run();
            }
            return found;
        }
        @Override public BffTopup markPaid(String id, String providerRef) {
            var t = byId.get(id);
            var next = new BffTopup(t.id(), t.accountId(), t.provider(), t.channel(), t.amount(),
                t.currency(), BffTopup.Status.PAID, t.idempotencyKey(), providerRef, t.payUrl(),
                t.refundRef(), t.refundedAt(), t.createdAt(), Instant.now(), t.refundReason(),
                t.refundReissueAttempts());
            byId.put(id, next);
            return next;
        }
        @Override public BffTopup markFailed(String id) { return byId.get(id); }
        @Override public BffTopup beginRefund(String id, String refundRef, String reason) {
            return beginRefundAndDebit(id, refundRef, reason);
        }
        @Override public BffTopup finishRefund(String id) { return byId.get(id); }
        @Override public BffTopup resetRefund(String id) { return byId.get(id); }
        @Override public Optional<BffTopup> findByRefundRef(String refundRef) {
            return byId.values().stream().filter(t -> refundRef.equals(t.refundRef()))
                .findFirst();
        }
        @Override public List<RefundDue> refundsDue(Instant now, int limit) { return List.of(); }
        @Override public void markRefundChecked(String id, Instant next, int attempts, int reissue) {}
        @Override public void markRefundReissueAttempt(String id, int reissue) {}
        @Override public List<BffTopup> list(String accountId, int limit) {
            return new ArrayList<>(byId.values());
        }
        @Override public BffTopup beginRefundAndDebit(String id, String refundRef, String reason) {
            var t = byId.get(id);
            if (t.status() != BffTopup.Status.PAID) return t;
            forceRefunding(id, refundRef, reason);
            return byId.get(id);
        }
        @Override public BffTopup revertRefundAndCredit(String id) { return byId.get(id); }
        @Override public BffTopup reconcileGenericRefund(String id) { return byId.get(id); }
    }
}
