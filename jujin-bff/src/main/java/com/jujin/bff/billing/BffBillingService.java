package com.jujin.bff.billing;

import com.jujin.bff.json.BffJson;
import com.jujin.bff.model.BffBill;
import com.jujin.bff.model.BffInsufficientFundsException;
import com.jujin.bff.port.BffBillStorePort;
import com.jujin.bff.port.BffWalletStorePort;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 将 Cloud 的 turn_bill 落成 BFF 账单，并按账户钱包扣费。
 *
 * <p>顺序：先创建/找到 PENDING 账单 → 用 turn 级 reference 幂等扣款 → 标记 SETTLED。
 * 扣款失败保留 PENDING 或标 FAILED；对账可以重试 PENDING（钱包 reference 保证不会重复扣）。
 */
public final class BffBillingService {

    @FunctionalInterface
    public interface CloudFetcher {
        public BffBillingClient.CloudBill fetch(String userId, String accountId,
                                         String sessionId, String turnId);
    }

    public record ReconcileResult(int checked, int settled, int failed, int pending) {
        public Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("checked", checked);
            m.put("settled", settled);
            m.put("failed", failed);
            m.put("pending", pending);
            return m;
        }
    }

    private static final int MAX_ATTEMPTS = 5;
    private static final long BASE_BACKOFF_SECONDS = 30;
    private static final long MAX_BACKOFF_SECONDS = 3600;
    private static final int BATCH = 50;

    public static final class RefundException extends RuntimeException {
        public final int status;
        public final String code;

        public RefundException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    private final BffBillStorePort bills;
    private final BffWalletStorePort wallets;
    private final CloudFetcher client;
    private final BffRefundPolicy refundPolicy;

    public BffBillingService(BffBillStorePort bills, BffWalletStorePort wallets, CloudFetcher client) {
        this(bills, wallets, client, BffRefundPolicy.permissive());
    }

    public BffBillingService(BffBillStorePort bills, BffWalletStorePort wallets, CloudFetcher client,
                      BffRefundPolicy refundPolicy) {
        this.bills = bills;
        this.wallets = wallets;
        this.client = client;
        this.refundPolicy = refundPolicy == null ? BffRefundPolicy.permissive() : refundPolicy;
    }

    /** Cloud 返回 404 时也落一条 PENDING，后台/显式对账可按 turn 重试。 */
    public BffBill recordPending(String userId, String accountId, String sessionId, String turnId)
            throws IOException {
        return bills.create(userId, accountId, sessionId, turnId,
            BigDecimal.ZERO, "CNY");
    }

    /**
     * 用 Cloud 账单响应扣费；amount 缺失/非法时保留 PENDING，不猜测金额。
     */
    public BffBill recordFromCloud(String userId, String accountId, String sessionId, String turnId,
                            String cloudJson) throws IOException {
        var fields = BffJson.stringFields(cloudJson);
        String rawAmount = fields.getOrDefault("amount", "");
        BigDecimal amount;
        try {
            amount = rawAmount.isBlank() ? BigDecimal.ZERO : new BigDecimal(rawAmount);
        } catch (NumberFormatException e) {
            amount = BigDecimal.ZERO;
        }
        var bill = bills.create(userId, accountId, sessionId, turnId, amount,
            fields.getOrDefault("currency", "CNY"));
        if (bill.status() == BffBill.Status.SETTLED || bill.status() == BffBill.Status.FAILED
                || bill.status() == BffBill.Status.REFUNDED) {
            return bill;
        }
        if (amount.signum() <= 0) {
            return bills.retryLater(bill.id(), "MISSING_AMOUNT", MAX_ATTEMPTS,
                Instant.now().plusSeconds(backoffSeconds(bill.attempts() + 1)));
        }
        try {
            wallets.debit(accountId, amount, reference(sessionId, turnId));
            return bills.settleWithAmount(bill.id(), amount, bill.currency());
        } catch (BffInsufficientFundsException e) {
            // 保留 PENDING 并退避；充值后对账仍可重试，钱包 reference 保证不会重复扣款。
            return bills.retryLater(bill.id(), "INSUFFICIENT_FUNDS", MAX_ATTEMPTS,
                Instant.now().plusSeconds(backoffSeconds(bill.attempts() + 1)));
        }
    }

    /** SSE 正常结束/客户端断开后按 turn 拉取账单并扣费；重复调用幂等。 */
    public BffBill settleTurn(String userId, String accountId, String sessionId, String turnId)
            throws IOException {
        if (sessionId == null || sessionId.isBlank() || turnId == null || turnId.isBlank()) {
            return null;
        }
        var cloud = client.fetch(userId, accountId, sessionId, turnId);
        if (cloud.status() != 200) {
            // Cloud 404 或暂时 5xx/超时：必须落 PENDING 账单，否则这次用量永远没有对账入口。
            return recordPending(userId, accountId, sessionId, turnId);
        }
        return recordFromCloud(userId, accountId, sessionId, turnId, cloud.body());
    }

    /** 对已结算账单退款：先按 bill 级 reference 入账，再标 REFUNDED；重复调用幂等。 */
    public BffBill refund(String accountId, String billId) throws IOException {
        return refund(accountId, billId, null);
    }

    public BffBill refund(String accountId, String billId, String approvalToken) throws IOException {
        var bill = bills.findById(billId)
            .orElseThrow(() -> new IllegalArgumentException("账单不存在: " + billId));
        if (!bill.accountId().equals(accountId)) {
            throw new IllegalArgumentException("账单不属于当前账户");
        }
        if (bill.status() == BffBill.Status.REFUNDED) return bill;
        if (bill.status() != BffBill.Status.SETTLED) {
            throw new RefundException(409, "BILL_NOT_SETTLED", "只有已结算账单可以退款");
        }
        if (!refundPolicy.withinWindow(bill, Instant.now())) {
            throw new RefundException(409, "REFUND_WINDOW_EXPIRED", "已超过可退款时间窗口");
        }
        if (refundPolicy.requiresApproval(bill.amount())
                && !refundPolicy.approvalValid(approvalToken, bill.id(), accountId, bill.amount())) {
            throw new RefundException(403, "REFUND_APPROVAL_REQUIRED", "该金额退款需要审批");
        }
        wallets.credit(accountId, bill.amount(), "refund:" + bill.id());
        return bills.markRefunded(bill.id());
    }

    public ReconcileResult reconcile(String accountId) {
        return reconcileBills(bills.pendingDue(accountId, Instant.now(), BATCH));
    }

    /** 定时后台任务入口：扫描全部账户中到期可重试的 PENDING 账单。 */
    public ReconcileResult reconcileAll() {
        return reconcileBills(bills.pendingDue(Instant.now(), BATCH));
    }

    private ReconcileResult reconcileBills(List<BffBill> open) {
        int checked = 0, settled = 0, failed = 0, pending = 0;
        for (var bill : open) {
            checked++;
            if (client == null) {
                pending++;
                continue;
            }
            var cloud = client.fetch(bill.userId(), bill.accountId(), bill.sessionId(), bill.turnId());
            if (cloud.status() != 200) {
                String reason = cloud.status() == 404 ? "BILL_NOT_FOUND"
                    : cloud.status() == 0 ? "UPSTREAM_UNAVAILABLE"
                    : "CLOUD_HTTP_" + cloud.status();
                try {
                    var updated = bills.retryLater(bill.id(), reason, MAX_ATTEMPTS,
                        Instant.now().plusSeconds(backoffSeconds(bill.attempts() + 1)));
                    if (updated.status() == BffBill.Status.FAILED) failed++;
                    else pending++;
                } catch (IOException e) {
                    pending++;
                }
                continue;
            }
            try {
                var updated = recordFromCloud(bill.userId(), bill.accountId(), bill.sessionId(),
                    bill.turnId(), cloud.body());
                if (updated.status() == BffBill.Status.SETTLED) settled++;
                else if(updated.status() == BffBill.Status.FAILED) failed++;
                else pending++;
            } catch (IOException e) {
                try {
                    bills.retryLater(bill.id(), "LOCAL_IO", MAX_ATTEMPTS,
                        Instant.now().plusSeconds(backoffSeconds(bill.attempts() + 1)));
                } catch (IOException ignored) {}
                pending++;
            }
        }
        return new ReconcileResult(checked, settled, failed, pending);
    }

    private static long backoffSeconds(int attempts) {
        long delay = BASE_BACKOFF_SECONDS << Math.min(6, Math.max(0, attempts - 1));
        return Math.min(delay, MAX_BACKOFF_SECONDS);
    }

    private static String reference(String sessionId, String turnId) {
        return "turn:" + sessionId + ":" + turnId;
    }
}
