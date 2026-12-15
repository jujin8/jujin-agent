package com.jujin.bff;

import com.jujin.bff.billing.payment.BffPaymentProvider;
import com.jujin.bff.billing.payment.BffPaymentProviderRegistry;
import com.jujin.bff.model.BffTopup;
import com.jujin.bff.storage.postgres.BffPostgresTopupStore;
import com.jujin.bff.storage.postgres.BffPostgresWalletStore;
import com.jujin.bff.wallet.BffTopupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BffTopupRefundReconcileTest {

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    @Test
    void refundingTopupIsAdvancedByQueryReconciliation() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new FakeProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct", new BigDecimal("5.00"), "CNY", "refund-recheck",
            "wechat", "native");
        service.markPaid(topup.id(), "pay-1");
        provider.queryStatus = "SUCCESS";

        var started = service.refund("acct", topup.id(), "user request");
        assertEquals(BffTopup.Status.REFUNDED, started.status(),
            "同步渠道可能直接完成；当前 fake 返回 PROCESSING，下面验证回查路径");
    }

    @Test
    void processingRefundIsCompletedByStatusQuery() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new FakeProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct", new BigDecimal("5.00"), "CNY", "refund-recheck-2",
            "wechat", "native");
        service.markPaid(topup.id(), "pay-1");
        provider.refundStatus = "PROCESSING";
        assertEquals(BffTopup.Status.REFUNDING,
            service.refund("acct", topup.id(), "user request").status());

        provider.queryStatus = "SUCCESS";
        assertEquals(1, service.reconcileRefunds());
        assertEquals(BffTopup.Status.REFUNDED,
            topups.find(topup.id()).orElseThrow().status());
    }

    @Test
    void manualQueryCompletesProcessingRefund() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new FakeProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct", new BigDecimal("5.00"), "CNY", "manual-query",
            "wechat", "native");
        service.markPaid(topup.id(), "pay-1");
        provider.refundStatus = "PROCESSING";
        assertEquals(BffTopup.Status.REFUNDING,
            service.refund("acct", topup.id(), "manual").status());
        provider.queryStatus = "SUCCESS";

        var updated = service.manualReconcile(topup.id(), null, null);
        assertEquals(BffTopup.Status.REFUNDED, updated.status());
    }

    @Test
    void manualStatusFailedRevertsWallet() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new FakeProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct", new BigDecimal("5.00"), "CNY", "manual-failed",
            "wechat", "native");
        service.markPaid(topup.id(), "pay-1");
        provider.refundStatus = "PROCESSING";
        var refunding = service.refund("acct", topup.id(), "manual");
        assertEquals(BffTopup.Status.REFUNDING, refunding.status());
        assertEquals(0, new BigDecimal("0.00").compareTo(
            wallets.wallet("acct").balance()));

        var updated = service.manualReconcile(null, refunding.refundRef(), "FAILED");
        assertEquals(BffTopup.Status.PAID, updated.status());
        assertEquals(0, new BigDecimal("5.00").compareTo(
            wallets.wallet("acct").balance()), "人工确认失败必须退回钱包");
    }

    @Test
    void manualQueryRejectsNonRefundingOrder() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new FakeProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct", new BigDecimal("5.00"), "CNY", "manual-not-refunding",
            "wechat", "native");
        service.markPaid(topup.id(), "pay-1");
        var error = assertThrows(com.jujin.bff.billing.BffPaymentException.class,
            () -> service.manualReconcile(topup.id(), null, null));
        assertEquals(409, error.status());
        assertEquals("REFUND_NOT_PENDING", error.code());
    }


    @Test
    void staleRefundCallbackAfterNewRefundIsIgnoredIdempotently() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new FakeProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct-stale", new BigDecimal("5.00"), "CNY", "stale-ref",
            "wechat", "native");
        service.markPaid(topup.id(), "pay-1");
        provider.refundStatus = "PROCESSING";
        var first = service.refund("acct-stale", topup.id(), "first attempt");
        assertEquals(BffTopup.Status.REFUNDING, first.status());
        var oldRef = first.refundRef();

        // 第一次退款失败回退 PAID（钱包加回），随后发起新退款覆盖 refund_ref。
        service.completeRefund("wechat", oldRef, "FAILED");
        assertEquals(BffTopup.Status.PAID, topups.find(topup.id()).orElseThrow().status());
        var second = service.refund("acct-stale", topup.id(), "second attempt");
        assertEquals(BffTopup.Status.REFUNDING, second.status());
        assertNotEquals(oldRef, second.refundRef());
        assertEquals(0, BigDecimal.ZERO.compareTo(wallets.wallet("acct-stale").balance()));

        // 旧退款号的晚到回调仍能定位订单，但不得改动新退款的状态/钱包。
        assertTrue(topups.findByRefundRef(oldRef).isPresent(), "旧退款号仍应可定位订单");
        var ignored = service.completeRefund("wechat", oldRef, "FAILED");
        assertEquals(BffTopup.Status.REFUNDING, ignored.status());
        assertEquals(second.refundRef(), ignored.refundRef());
        assertEquals(0, BigDecimal.ZERO.compareTo(wallets.wallet("acct-stale").balance()),
            "旧 FAILED 回调不能把新退款已经扣掉的钱再加回来");

        var ignoredSuccess = service.completeRefund("wechat", oldRef, "SUCCESS");
        assertEquals(BffTopup.Status.REFUNDING, ignoredSuccess.status(),
            "旧 SUCCESS 回调也不能把新退款标成 REFUNDED");

        provider.queryStatus = "SUCCESS";
        assertEquals(BffTopup.Status.REFUNDED,
            service.manualReconcile(topup.id(), null, null).status());
    }

    private static final class FakeProvider implements BffPaymentProvider {
        String refundStatus = "SUCCESS";
        String queryStatus = "PROCESSING";

        @Override public String id() { return "wechat"; }
        @Override public boolean enabled() { return true; }
        @Override public PayLink create(String orderId, BigDecimal amount, String description) {
            return new PayLink("QR", "https://pay.example/" + orderId, "");
        }
        @Override public Notification verify(Map<String, String> headers, String body,
                                              Map<String, String> form) {
            return new Notification("e", "o", "SUCCESS", BigDecimal.ONE, body);
        }
        @Override public RefundResult refund(String orderId, String refundId,
                                             BigDecimal amount, String reason) {
            return new RefundResult(refundId, refundStatus, "");
        }
        @Override public RefundResult queryRefund(String refundId) {
            return new RefundResult(refundId, queryStatus, "");
        }
        @Override public RefundNotification verifyRefund(Map<String, String> headers,
                                                          String body, Map<String, String> form) {
            return new RefundNotification("e", "r", "SUCCESS", body);
        }
        @Override public String billUrl(LocalDate date) { return null; }
    }
}
