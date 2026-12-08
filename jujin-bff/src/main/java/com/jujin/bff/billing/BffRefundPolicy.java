package com.jujin.bff.billing;

import com.jujin.bff.security.BffSignature;
import com.jujin.bff.model.BffBill;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;

/** 退款时间窗口 + 高金额审批策略；审批 token 是运维/财务侧 HMAC，不接受客户端自报。 */
public final class BffRefundPolicy {

    static final BigDecimal DEFAULT_AUTO_LIMIT = new BigDecimal("10.00");

    private final long windowHours;
    private final BigDecimal autoApproveLimit;
    private final String approvalSecret;

    public BffRefundPolicy(long windowHours, BigDecimal autoApproveLimit, String approvalSecret) {
        this.windowHours = Math.max(0, windowHours);
        this.autoApproveLimit = autoApproveLimit == null
            ? DEFAULT_AUTO_LIMIT : autoApproveLimit;
        this.approvalSecret = approvalSecret == null ? "" : approvalSecret;
    }

    public static BffRefundPolicy permissive() {
        return new BffRefundPolicy(24 * 365, new BigDecimal("999999999"), "");
    }

    public boolean withinWindow(BffBill bill, Instant now) {
        if (windowHours <= 0) return true;
        Instant base = bill.settledAt() != null ? bill.settledAt() : bill.createdAt();
        return base != null && !now.isAfter(base.plus(Duration.ofHours(windowHours)));
    }

    public boolean requiresApproval(BigDecimal amount) {
        return amount != null && amount.compareTo(autoApproveLimit) > 0;
    }

    public boolean approvalValid(String token, String billId, String accountId, BigDecimal amount) {
        if (approvalSecret.length() < 32 || token == null || token.isBlank()) return false;
        String expected = BffSignature.sign(approvalSecret,
            "refund|" + billId + "|" + accountId + "|" + amount.toPlainString());
        return BffSignature.constantTimeEquals(expected, token);
    }
}
