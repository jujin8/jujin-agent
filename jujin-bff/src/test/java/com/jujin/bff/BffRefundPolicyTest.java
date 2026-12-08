package com.jujin.bff;

import com.jujin.bff.security.BffSignature;
import com.jujin.bff.model.BffBill;
import com.jujin.bff.billing.BffBillingService;
import com.jujin.bff.billing.BffRefundPolicy;
import com.jujin.bff.storage.postgres.BffPostgresBillStore;
import com.jujin.bff.storage.postgres.BffPostgresWalletStore;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class BffRefundPolicyTest {

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    @Test
    void windowAndApprovalThresholdAreEnforced() {
        var now = Instant.now();
        var bill = new BffBill("b1", "u1", "acct", "s1", "t1", new BigDecimal("50.00"),
            "CNY", BffBill.Status.SETTLED, now.minusSeconds(7200), now.minusSeconds(3600),
            0, null, "");
        var policy = new BffRefundPolicy(24, new BigDecimal("10.00"), "r".repeat(32));

        assertTrue(policy.withinWindow(bill, now));
        var oldBill = new BffBill("b2", "u1", "acct", "s1", "t2", new BigDecimal("50.00"),
            "CNY", BffBill.Status.SETTLED, now.minusSeconds(7200), now.minusSeconds(7200),
            0, null, "");
        assertFalse(new BffRefundPolicy(1, new BigDecimal("10.00"), "r".repeat(32))
            .withinWindow(oldBill, now));

        assertFalse(policy.requiresApproval(new BigDecimal("10.00")));
        assertTrue(policy.requiresApproval(new BigDecimal("10.01")));
        String token = BffSignature.sign("r".repeat(32),
            "refund|b1|acct|50.00");
        assertTrue(policy.approvalValid(token, "b1", "acct", new BigDecimal("50.00")));
        assertFalse(policy.approvalValid(token, "b1", "other", new BigDecimal("50.00")));
    }

    @Test
    void highValueRefundRequiresApprovalAndIsIdempotent(@TempDir Path dir) throws Exception {
        var wallet = new BffPostgresWalletStore(BffTestPg.pg());
        var bills = new BffPostgresBillStore(BffTestPg.pg());
        var secret = "r".repeat(32);
        var service = new BffBillingService(bills, wallet, null,
            new BffRefundPolicy(24, new BigDecimal("10.00"), secret));
        var bill = bills.create("u1", "acct", "s1", "t1", new BigDecimal("50.00"), "CNY");
        bills.settle(bill.id());

        var denied = assertThrows(BffBillingService.RefundException.class,
            () -> service.refund("acct", bill.id()));
        assertEquals(403, denied.status);
        assertEquals("REFUND_APPROVAL_REQUIRED", denied.code);

        String token = BffSignature.sign(secret, "refund|" + bill.id()
            + "|acct|" + bills.findById(bill.id()).orElseThrow().amount().toPlainString());
        service.refund("acct", bill.id(), token);
        service.refund("acct", bill.id(), token);
        assertEquals(0, new BigDecimal("50.00").compareTo(wallet.wallet("acct").balance()));
        assertEquals(BffBill.Status.REFUNDED, bills.findById(bill.id()).orElseThrow().status());
    }
}
