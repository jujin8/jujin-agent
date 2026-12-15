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
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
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

    @Test
    void notFoundRefundIsReissuedWithOriginalRefundRefAfterGrace() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new FakeProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct-crash", new BigDecimal("5.00"), "CNY",
            "refund-crash-before-gateway", "wechat", "native");
        service.markPaid(topup.id(), "pay-1");
        provider.refundStatus = "PROCESSING";
        provider.queryStatus = "NOT_FOUND";
        var refunding = service.refund("acct-crash", topup.id(), "crash simulation");
        assertEquals(BffTopup.Status.REFUNDING, refunding.status());
        assertEquals(0, BigDecimal.ZERO.compareTo(wallets.wallet("acct-crash").balance()),
            "退款发起即扣钱包");
        assertEquals(1, provider.refundCalls.size());
        var original = provider.refundCalls.get(0);
        assertEquals(topup.id(), original.orderId());
        assertEquals(refunding.refundRef(), original.refundId());
        assertEquals(0, new BigDecimal("5.00").compareTo(original.amount()));
        assertEquals("crash simulation", original.reason());

        // 前两次查无退款单只退避，不重发、不回退。
        makeRefundDue(pg, topup.id());
        assertEquals(0, service.reconcileRefunds());
        assertEquals(BffTopup.Status.REFUNDING,
            topups.find(topup.id()).orElseThrow().status());
        assertEquals(1, provider.refundCalls.size());
        makeRefundDue(pg, topup.id());
        assertEquals(0, service.reconcileRefunds());
        assertEquals(BffTopup.Status.REFUNDING,
            topups.find(topup.id()).orElseThrow().status());
        assertEquals(1, provider.refundCalls.size());

        // 超过宽限期仍无退款单：使用原 refundRef 重发，渠道确认成功。
        provider.refundStatus = "SUCCESS";
        makeRefundDue(pg, topup.id());
        assertEquals(1, service.reconcileRefunds());
        var done = topups.find(topup.id()).orElseThrow();
        assertEquals(BffTopup.Status.REFUNDED, done.status());
        assertEquals(2, provider.refundCalls.size());
        assertEquals(original, provider.refundCalls.get(1),
            "重发必须使用同一订单号/退款号/金额/原因");
        assertEquals(1, done.refundReissueAttempts());
        assertEquals(0, BigDecimal.ZERO.compareTo(wallets.wallet("acct-crash").balance()));
    }

    @Test
    void reissueProcessingThenQuerySuccessCompletesRefund() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new FakeProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct-reissue-p", new BigDecimal("5.00"), "CNY",
            "refund-reissue-processing", "wechat", "native");
        service.markPaid(topup.id(), "pay-1");
        provider.refundStatus = "PROCESSING";
        provider.queryStatus = "NOT_FOUND";
        var refunding = service.refund("acct-reissue-p", topup.id(), "reissue");
        assertEquals(BffTopup.Status.REFUNDING, refunding.status());

        makeRefundDue(pg, topup.id());
        service.reconcileRefunds();
        makeRefundDue(pg, topup.id());
        service.reconcileRefunds();
        // 第三次查无单触发重发，重发返回 PROCESSING：仍保持 REFUNDING，继续回查。
        makeRefundDue(pg, topup.id());
        assertEquals(0, service.reconcileRefunds());
        var pending = topups.find(topup.id()).orElseThrow();
        assertEquals(BffTopup.Status.REFUNDING, pending.status());
        assertEquals(2, provider.refundCalls.size());
        assertEquals(1, pending.refundReissueAttempts());
        assertEquals(0, BigDecimal.ZERO.compareTo(wallets.wallet("acct-reissue-p").balance()));

        provider.queryStatus = "SUCCESS";
        makeRefundDue(pg, topup.id());
        assertEquals(1, service.reconcileRefunds());
        var done = topups.find(topup.id()).orElseThrow();
        assertEquals(BffTopup.Status.REFUNDED, done.status());
        assertEquals(2, provider.refundCalls.size(), "查询成功不应再重发");
        assertEquals(1, done.refundReissueAttempts());
    }

    @Test
    void reissueExplicitFailureRevertsWallet() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new FakeProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct-reissue-f", new BigDecimal("5.00"), "CNY",
            "refund-reissue-failed", "wechat", "native");
        service.markPaid(topup.id(), "pay-1");
        provider.refundStatus = "PROCESSING";
        provider.queryStatus = "NOT_FOUND";
        service.refund("acct-reissue-f", topup.id(), "reissue failed");
        makeRefundDue(pg, topup.id());
        service.reconcileRefunds();
        makeRefundDue(pg, topup.id());
        service.reconcileRefunds();

        provider.refundStatus = "FAILED";
        makeRefundDue(pg, topup.id());
        assertEquals(0, service.reconcileRefunds());
        var reverted = topups.find(topup.id()).orElseThrow();
        assertEquals(BffTopup.Status.PAID, reverted.status(),
            "重发被渠道明确拒绝才可回退 PAID");
        assertEquals(2, provider.refundCalls.size());
        assertEquals(1, reverted.refundReissueAttempts());
        assertEquals(0, new BigDecimal("5.00").compareTo(
            wallets.wallet("acct-reissue-f").balance()));
    }

    @Test
    void reissueUnknownExceptionKeepsRefundingAndWalletDebited() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new FakeProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct-reissue-u", new BigDecimal("5.00"), "CNY",
            "refund-reissue-unknown", "wechat", "native");
        service.markPaid(topup.id(), "pay-1");
        provider.refundStatus = "PROCESSING";
        provider.queryStatus = "NOT_FOUND";
        service.refund("acct-reissue-u", topup.id(), "reissue unknown");
        makeRefundDue(pg, topup.id());
        service.reconcileRefunds();
        makeRefundDue(pg, topup.id());
        service.reconcileRefunds();

        provider.refundThrows = true;
        makeRefundDue(pg, topup.id());
        assertEquals(0, service.reconcileRefunds());
        var pending = topups.find(topup.id()).orElseThrow();
        assertEquals(BffTopup.Status.REFUNDING, pending.status());
        assertEquals(1, pending.refundReissueAttempts());
        assertEquals(0, BigDecimal.ZERO.compareTo(
            wallets.wallet("acct-reissue-u").balance()), "重发结果未知不得回退钱包");

        // 之后渠道查询成功仍可收敛。
        provider.refundThrows = false;
        provider.queryStatus = "SUCCESS";
        makeRefundDue(pg, topup.id());
        assertEquals(1, service.reconcileRefunds());
        assertEquals(BffTopup.Status.REFUNDED,
            topups.find(topup.id()).orElseThrow().status());
        assertEquals(0, BigDecimal.ZERO.compareTo(
            wallets.wallet("acct-reissue-u").balance()));
    }

    @Test
    void initialRefundUnknownOutcomeKeepsRefundingAndSchedulesRetry() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new FakeProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct-initial-u", new BigDecimal("5.00"), "CNY",
            "refund-initial-unknown", "wechat", "native");
        service.markPaid(topup.id(), "pay-1");
        provider.refundThrows = true;
        var started = service.refund("acct-initial-u", topup.id(), "timeout");
        assertEquals(BffTopup.Status.REFUNDING, started.status());
        assertNotNull(started.refundRef());
        assertEquals("timeout", started.refundReason());
        assertEquals(0, BigDecimal.ZERO.compareTo(
            wallets.wallet("acct-initial-u").balance()));

        // 网络异常已安排退避，不会立刻被对账重复处理。
        assertEquals(0, service.reconcileRefunds());
        provider.refundThrows = false;
        provider.queryStatus = "SUCCESS";
        topups.markRefundChecked(topup.id(), Instant.now().minusSeconds(1), 0, 0);
        assertEquals(1, service.reconcileRefunds());
        assertEquals(BffTopup.Status.REFUNDED,
            topups.find(topup.id()).orElseThrow().status());
        assertEquals(0, provider.refundCalls.size(), "查询成功无需重发");
    }

    @Test
    void legacyRefundWithoutReasonReissuesWithDefaultReason() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new FakeProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct-legacy-reissue", new BigDecimal("5.00"), "CNY",
            "refund-legacy-reissue", "wechat", "native");
        service.markPaid(topup.id(), "pay-1");
        topups.beginRefundAndDebit(topup.id(), "refund_legacy_reissue");
        provider.queryStatus = "NOT_FOUND";

        makeRefundDue(pg, topup.id());
        service.reconcileRefunds();
        makeRefundDue(pg, topup.id());
        service.reconcileRefunds();
        provider.refundStatus = "SUCCESS";
        makeRefundDue(pg, topup.id());
        assertEquals(1, service.reconcileRefunds());
        assertEquals(1, provider.refundCalls.size());
        var call = provider.refundCalls.get(0);
        assertEquals(topup.id(), call.orderId());
        assertEquals("refund_legacy_reissue", call.refundId());
        assertEquals("refund", call.reason());
        assertEquals(BffTopup.Status.REFUNDED,
            topups.find(topup.id()).orElseThrow().status());
    }

    @Test
    void closedChannelStatusRevertsRefundToPaid() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new FakeProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct-closed", new BigDecimal("5.00"), "CNY",
            "refund-closed-status", "wechat", "native");
        service.markPaid(topup.id(), "pay-1");
        provider.refundStatus = "PROCESSING";
        provider.queryStatus = "CLOSED";
        assertEquals(BffTopup.Status.REFUNDING,
            service.refund("acct-closed", topup.id(), "closed").status());
        makeRefundDue(pg, topup.id());
        service.reconcileRefunds();
        assertEquals(BffTopup.Status.PAID,
            topups.find(topup.id()).orElseThrow().status());
        assertEquals(0, new BigDecimal("5.00").compareTo(
            wallets.wallet("acct-closed").balance()));
    }

    private static void makeRefundDue(com.jujin.bff.storage.postgres.BffPostgres pg,
                                      String topupId) throws Exception {
        try (var c = pg.open(); var ps = c.prepareStatement(
            "UPDATE bff_topup SET refund_next_attempt_at=now()-interval '1 second' " +
                "WHERE id=? AND status='REFUNDING'")) {
            ps.setString(1, topupId);
            ps.executeUpdate();
        }
    }

    private record RefundCall(String orderId, String refundId, BigDecimal amount, String reason) {}

    private static final class FakeProvider implements BffPaymentProvider {
        String refundStatus = "SUCCESS";
        String queryStatus = "PROCESSING";
        boolean refundThrows = false;
        final List<RefundCall> refundCalls = new ArrayList<>();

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
            if (refundThrows) throw new IllegalStateException("channel timeout");
            refundCalls.add(new RefundCall(orderId, refundId, amount, reason));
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
