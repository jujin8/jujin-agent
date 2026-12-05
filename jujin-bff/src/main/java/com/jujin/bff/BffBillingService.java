package com.jujin.bff;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 将 Cloud 的 turn_bill 落成 BFF 账单，并按账户钱包扣费。
 *
 * <p>顺序：先创建/找到 PENDING 账单 → 用 turn 级 reference 幂等扣款 → 标记 SETTLED。
 * 扣款失败保留 PENDING 或标 FAILED；对账可以重试 PENDING（钱包 reference 保证不会重复扣）。
 */
final class BffBillingService {

    record ReconcileResult(int checked, int settled, int failed, int pending) {
        Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("checked", checked);
            m.put("settled", settled);
            m.put("failed", failed);
            m.put("pending", pending);
            return m;
        }
    }

    private final BffBillStore bills;
    private final BffWalletStore wallets;
    private final BffBillingClient client;

    BffBillingService(BffBillStore bills, BffWalletStore wallets, BffBillingClient client) {
        this.bills = bills;
        this.wallets = wallets;
        this.client = client;
    }

    /** Cloud 返回 404 时也落一条 PENDING，后台/显式对账可按 turn 重试。 */
    BffBill recordPending(String userId, String accountId, String sessionId, String turnId)
            throws IOException {
        return bills.create(userId, accountId, sessionId, turnId,
            BigDecimal.ZERO, "CNY");
    }

    /**
     * 用 Cloud 账单响应扣费；amount 缺失/非法时保留 PENDING，不猜测金额。
     */
    BffBill recordFromCloud(String userId, String accountId, String sessionId, String turnId,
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
        if (amount.signum() <= 0) return bill;
        if (bill.status() == BffBill.Status.SETTLED || bill.status() == BffBill.Status.FAILED) {
            return bill;
        }
        try {
            wallets.debit(accountId, amount, reference(sessionId, turnId));
            return bills.settleWithAmount(bill.id(), amount, bill.currency());
        } catch (BffWalletStore.InsufficientFunds e) {
            // 余额不足不是不可恢复的账单错误：保留 PENDING，充值后对账可重试；
            // 钱包 reference 保证重试不会重复扣款。
            return bill;
        }
    }

    /** SSE 正常结束/客户端断开后按 turn 拉取账单并扣费；重复调用幂等。 */
    BffBill settleTurn(String userId, String accountId, String sessionId, String turnId)
            throws IOException {
        if (sessionId == null || sessionId.isBlank() || turnId == null || turnId.isBlank()) {
            return null;
        }
        var cloud = client.fetch(userId, accountId, sessionId, turnId);
        if (cloud.status() == 404) return recordPending(userId, accountId, sessionId, turnId);
        if (cloud.status() != 200) return null;
        return recordFromCloud(userId, accountId, sessionId, turnId, cloud.body());
    }

    /** 对已结算账单退款：先按 bill 级 reference 入账，再标 REFUNDED；重复调用幂等。 */
    BffBill refund(String accountId, String billId) throws IOException {
        var bill = bills.findById(billId)
            .orElseThrow(() -> new IllegalArgumentException("账单不存在: " + billId));
        if (!bill.accountId().equals(accountId)) {
            throw new IllegalArgumentException("账单不属于当前账户");
        }
        if (bill.status() == BffBill.Status.REFUNDED) return bill;
        if (bill.status() != BffBill.Status.SETTLED) {
            throw new IllegalStateException("只有已结算账单可以退款");
        }
        wallets.credit(accountId, bill.amount(), "refund:" + bill.id());
        return bills.markRefunded(bill.id());
    }

    ReconcileResult reconcile(String accountId) {
        int checked = 0, settled = 0, failed = 0, pending = 0;
        List<BffBill> open = bills.pending(accountId);
        for (var bill : open) {
            checked++;
            if (client == null) {
                pending++;
                continue;
            }
            var cloud = client.fetch(bill.userId(), bill.accountId(), bill.sessionId(), bill.turnId());
            if (cloud.status() == 404 || cloud.status() == 0) {
                pending++;
                continue;
            }
            if (cloud.status() != 200) {
                pending++;
                continue;
            }
            try {
                var updated = recordFromCloud(bill.userId(), bill.accountId(), bill.sessionId(),
                    bill.turnId(), cloud.body());
                if (updated.status() == BffBill.Status.SETTLED) settled++;
                else if (updated.status() == BffBill.Status.FAILED) failed++;
                else pending++;
            } catch (IOException e) {
                pending++;
            }
        }
        return new ReconcileResult(checked, settled, failed, pending);
    }

    private static String reference(String sessionId, String turnId) {
        return "turn:" + sessionId + ":" + turnId;
    }
}
