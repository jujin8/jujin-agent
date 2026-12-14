package com.jujin.bff;

import com.jujin.bff.model.BffBill;
import com.jujin.bff.storage.postgres.BffPostgresBillStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/** 账单退款状态 CAS：只有 SETTLED → REFUNDED，重复退款幂等（审计 A2）。 */
class BffBillRefundCasTest {

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    @Test
    void refundIsCasAndIdempotent() throws Exception {
        var bills = new BffPostgresBillStore(BffTestPg.pg());
        var bill = bills.create("u-cas", "acct-cas", "s-cas", "t-cas",
            new BigDecimal("1.00"), "CNY");

        assertThrows(IllegalStateException.class, () -> bills.markRefunded(bill.id()),
            "PENDING 账单不能标记退款");
        assertEquals(BffBill.Status.PENDING, bills.findById(bill.id()).orElseThrow().status());

        bills.settleWithAmount(bill.id(), new BigDecimal("1.00"), "CNY");
        var refunded = bills.markRefunded(bill.id());
        assertEquals(BffBill.Status.REFUNDED, refunded.status());

        var duplicate = bills.markRefunded(bill.id());
        assertEquals(BffBill.Status.REFUNDED, duplicate.status(), "重复退款应幂等返回");
    }
}
