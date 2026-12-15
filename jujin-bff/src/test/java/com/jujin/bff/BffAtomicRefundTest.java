package com.jujin.bff;

import com.jujin.bff.billing.BffPaymentException;
import com.jujin.bff.billing.payment.BffPaymentProvider;
import com.jujin.bff.billing.payment.BffPaymentProviderRegistry;
import com.jujin.bff.model.BffTopup;
import com.jujin.bff.storage.postgres.BffPostgres;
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

/** 退款原子性：订单状态 + 钱包扣款/回补必须在同一事务，崩溃窗口不产生凭空退款。 */
class BffAtomicRefundTest {

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    @Test
    void insufficientBalanceRollsBackWholeRefund() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var service = new BffTopupService(topups, wallets);

        var topup = topups.create("acct", new BigDecimal("5.00"), "CNY", "refund-no-money");
        service.markPaid(topup.id(), "pay-1");
        wallets.debit("acct", new BigDecimal("4.00"), "withdraw-1");   // 余额只剩 1
        int txBefore = txCount(pg, "acct");

        var error = assertThrows(BffPaymentException.class,
            () -> service.refund("acct", topup.id(), "user request"));
        assertEquals(409, error.status());
        assertEquals("INSUFFICIENT_BALANCE", error.code());

        assertEquals(BffTopup.Status.PAID, topups.find(topup.id()).orElseThrow().status(),
            "余额不足必须整笔回滚，订单仍 PAID");
        assertEquals(0, new BigDecimal("1.00").compareTo(wallets.wallet("acct").balance()));
        assertEquals(txBefore, txCount(pg, "acct"), "余额不足不得留下扣款流水");
    }

    @Test
    void channelFailureRevertsAtomicallyAndIsIdempotent() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new FailingProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct", new BigDecimal("5.00"), "CNY", "refund-fail",
            "wechat", "native");
        service.markPaid(topup.id(), "pay-1");

        var error = assertThrows(BffPaymentException.class,
            () -> service.refund("acct", topup.id(), "user request"));
        assertEquals(502, error.status());

        var restored = topups.find(topup.id()).orElseThrow();
        assertEquals(BffTopup.Status.PAID, restored.status());
        assertTrue(restored.refundRef() != null && !restored.refundRef().isBlank(),
            "回退必须保留 refund_ref，晚到的 FAILED 回调才能找到订单");
        assertEquals(0, new BigDecimal("5.00").compareTo(wallets.wallet("acct").balance()));
        assertEquals(1, revertTxCount(pg, "acct"), "回补流水只能有一条");

        // 幂等：重复回滚/重复回调不得再加钱或新增流水。
        var again = topups.revertRefundAndCredit(topup.id());
        assertEquals(BffTopup.Status.PAID, again.status());
        assertEquals(0, new BigDecimal("5.00").compareTo(wallets.wallet("acct").balance()));
        assertEquals(1, revertTxCount(pg, "acct"));
    }

    @Test
    void failedCallbackIsIdempotentAfterPaid() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new ProcessingProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct", new BigDecimal("5.00"), "CNY", "refund-callback",
            "wechat", "native");
        service.markPaid(topup.id(), "pay-1");
        var refunding = service.refund("acct", topup.id(), "user request");
        assertEquals(BffTopup.Status.REFUNDING, refunding.status());
        assertEquals(0, new BigDecimal("0.00").compareTo(wallets.wallet("acct").balance()));

        var failed = service.completeRefund("wechat", refunding.refundRef(), "FAILED");
        assertEquals(BffTopup.Status.PAID, failed.status());
        assertEquals(0, new BigDecimal("5.00").compareTo(wallets.wallet("acct").balance()));
        assertEquals(1, revertTxCount(pg, "acct"));

        // 渠道重复投递 FAILED：必须幂等返回，不能 409/404，也不能二次加钱。
        var repeated = service.completeRefund("wechat", refunding.refundRef(), "FAILED");
        assertEquals(BffTopup.Status.PAID, repeated.status());
        assertEquals(0, new BigDecimal("5.00").compareTo(wallets.wallet("acct").balance()));
        assertEquals(1, revertTxCount(pg, "acct"));
    }

    @Test
    void unknownChannelOutcomeKeepsRefundingAndReconcilesLater() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var provider = new UnknownOutcomeProvider();
        var service = new BffTopupService(topups, wallets,
            new BffPaymentProviderRegistry(List.of(provider)));

        var topup = topups.create("acct-unknown", new BigDecimal("5.00"), "CNY",
            "refund-unknown-outcome", "wechat", "native");
        service.markPaid(topup.id(), "pay-1");

        // 渠道超时/网络异常属于结果未知：不得回退钱包，保持 REFUNDING 等对账收敛。
        var started = service.refund("acct-unknown", topup.id(), "user request");
        assertEquals(BffTopup.Status.REFUNDING, started.status());
        assertNotNull(started.refundRef());
        assertEquals("user request", started.refundReason());
        assertEquals(0, BigDecimal.ZERO.compareTo(
            wallets.wallet("acct-unknown").balance()), "结果未知时钱包保持已扣");

        topups.markRefundChecked(topup.id(), java.time.Instant.now().minusSeconds(1), 0, 0);
        provider.queryStatus = "SUCCESS";
        assertEquals(1, service.reconcileRefunds());
        assertEquals(BffTopup.Status.REFUNDED,
            topups.find(topup.id()).orElseThrow().status());
        assertEquals(0, BigDecimal.ZERO.compareTo(
            wallets.wallet("acct-unknown").balance()));
    }

    @Test
    void genericRefundingTopupIsFinishedByReconcile() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var service = new BffTopupService(topups, wallets);

        var topup = topups.create("acct", new BigDecimal("5.00"), "CNY", "refund-generic");
        service.markPaid(topup.id(), "pay-1");
        // 模拟“原子扣款成功 + 进程崩溃”：订单停在 REFUNDING，没有回调也没有渠道可查。
        topups.beginRefundAndDebit(topup.id(), "refund_crash_generic");

        assertEquals(1, service.reconcileRefunds(), "generic REFUNDING 应收尾为 REFUNDED");
        assertEquals(BffTopup.Status.REFUNDED,
            topups.find(topup.id()).orElseThrow().status());
        assertEquals(0, new BigDecimal("0.00").compareTo(wallets.wallet("acct").balance()));
    }

    /**
     * 旧代码崩溃留下的“REFUNDING 但钱包没扣”存量行：收尾/回滚都不得加钱，
     * 更不能标成 REFUNDED —— 那等于凭空退款。
     */
    @Test
    void legacyRefundingWithoutDebitIsNotCreditedNorMarkedRefunded() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var service = new BffTopupService(topups, wallets);

        // 1) generic 收尾：没有扣款流水 → 回 PAID，不标 REFUNDED。
        var a = topups.create("acct", new BigDecimal("5.00"), "CNY", "legacy-generic");
        service.markPaid(a.id(), "pay-1");
        topups.beginRefund(a.id(), "refund_legacy_generic");   // 旧路径：只改状态不扣款
        service.reconcileRefunds();
        assertEquals(BffTopup.Status.PAID, topups.find(a.id()).orElseThrow().status(),
            "没有扣款的 REFUNDING 不能被收尾成 REFUNDED");
        assertEquals(0, new BigDecimal("5.00").compareTo(wallets.wallet("acct").balance()));
        assertEquals(0, revertTxCount(pg, "acct"), "没扣过款就不能有回补流水");

        // 2) FAILED 回调：同样只回状态，不加钱。
        var b = topups.create("acct", new BigDecimal("5.00"), "CNY", "legacy-callback");
        service.markPaid(b.id(), "pay-1");
        topups.beginRefund(b.id(), "refund_legacy_callback");
        var failed = service.completeRefund("wechat", "refund_legacy_callback", "FAILED");
        assertEquals(BffTopup.Status.PAID, failed.status());
        // 两笔已支付充值各入账 5.00；FAILED 不得再加钱。
        assertEquals(0, new BigDecimal("10.00").compareTo(wallets.wallet("acct").balance()));
        assertEquals(0, revertTxCount(pg, "acct"));
    }

    private static int txCount(BffPostgres pg, String accountId) throws Exception {
        try (var c = pg.open(); var ps = c.prepareStatement(
            "SELECT COUNT(*) FROM bff_wallet_tx WHERE account_id=?")) {
            ps.setString(1, accountId);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static int revertTxCount(BffPostgres pg, String accountId) throws Exception {
        try (var c = pg.open(); var ps = c.prepareStatement(
            "SELECT COUNT(*) FROM bff_wallet_tx WHERE account_id=? AND reference LIKE 'refund-revert:%'")) {
            ps.setString(1, accountId);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static class ProcessingProvider implements BffPaymentProvider {
        String refundStatus = "PROCESSING";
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

    private static final class FailingProvider extends ProcessingProvider {
        @Override public RefundResult refund(String orderId, String refundId,
                                             BigDecimal amount, String reason) {
            return new RefundResult(refundId, "FAILED", "channel rejected");
        }
    }

    private static final class UnknownOutcomeProvider extends ProcessingProvider {
        @Override public RefundResult refund(String orderId, String refundId,
                                             BigDecimal amount, String reason) {
            throw new IllegalStateException("channel timeout");
        }
    }
}
