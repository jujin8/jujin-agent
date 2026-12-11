package com.jujin.bff;

import com.jujin.bff.billing.BffPaymentException;
import com.jujin.bff.model.BffTopup;
import com.jujin.bff.storage.postgres.BffPostgresTopupStore;
import com.jujin.bff.storage.postgres.BffPostgresWalletStore;
import com.jujin.bff.wallet.BffTopupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 充值回调金额守卫：渠道通知金额与订单金额不一致时不得入账、不得推进订单。
 *
 * <p>这是"HTTP 200/签名通过"之外的独立校验 —— 真实支付前必须挡住
 * “用 1 分钱支付换 100 元额度”这类金额篡改（签名只保证通知来自渠道，
 * 不保证金额就是本订单的金额）。
 */
class BffTopupServiceAmountGuardTest {

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    private BffTopupService service() throws Exception {
        var db = BffTestPg.pg();
        return new BffTopupService(new BffPostgresTopupStore(db), new BffPostgresWalletStore(db));
    }

    private BffPostgresTopupStore topups() throws Exception {
        return new BffPostgresTopupStore(BffTestPg.pg());
    }

    private BffPostgresWalletStore wallets() throws Exception {
        return new BffPostgresWalletStore(BffTestPg.pg());
    }

    @Test
    void mismatchedNotifiedAmountThrowsAndLeavesOrderAndWalletUntouched() throws Exception {
        var service = service();
        var topup = service.create("acct-amt", new BigDecimal("5.00"), "amt-mismatch-1");

        var e = assertThrows(BffPaymentException.class, () ->
            service.markPaid(topup.id(), "wechat-tx-1", new BigDecimal("5.01")));
        assertEquals(400, e.status());
        assertEquals("PAYMENT_AMOUNT_MISMATCH", e.code());
        assertEquals(BffTopup.Status.PENDING, topups().find(topup.id()).orElseThrow().status());
        assertEquals(0, wallets().wallet("acct-amt").balance().compareTo(BigDecimal.ZERO));
    }

    @Test
    void smallerNotifiedAmountIsAlsoRejected() throws Exception {
        var service = service();
        var topup = service.create("acct-amt", new BigDecimal("100.00"), "amt-mismatch-2");

        var e = assertThrows(BffPaymentException.class, () ->
            service.markPaid(topup.id(), "wechat-tx-2", new BigDecimal("0.01")));
        assertEquals("PAYMENT_AMOUNT_MISMATCH", e.code());
        assertEquals(BffTopup.Status.PENDING, topups().find(topup.id()).orElseThrow().status());
        assertEquals(0, wallets().wallet("acct-amt").balance().compareTo(BigDecimal.ZERO));
    }

    @Test
    void equalAmountWithDifferentScaleIsAccepted() throws Exception {
        var service = service();
        var topup = service.create("acct-amt", new BigDecimal("5.00"), "amt-equal-1");

        // compareTo 忽略精度：5.0 == 5.00。
        var paid = service.markPaid(topup.id(), "alipay-tx-1", new BigDecimal("5.0"));
        assertEquals(BffTopup.Status.PAID, paid.status());
        assertEquals(0, wallets().wallet("acct-amt").balance().compareTo(new BigDecimal("5.00")));
    }

    @Test
    void twoArgMarkPaidStaysCompatibleForGenericCallback() throws Exception {
        var service = service();
        var topup = service.create("acct-amt", new BigDecimal("7.00"), "amt-generic-1");

        var paid = service.markPaid(topup.id(), "generic-ref-1");
        assertEquals(BffTopup.Status.PAID, paid.status());
        assertEquals(0, wallets().wallet("acct-amt").balance().compareTo(new BigDecimal("7.00")));
    }

    @Test
    void alreadyPaidOrderIsIdempotentEvenWithDifferentAmount() throws Exception {
        var service = service();
        var topup = service.create("acct-amt", new BigDecimal("5.00"), "amt-idem-1");
        service.markPaid(topup.id(), "alipay-tx-2", new BigDecimal("5.00"));

        // 重复通知：非 PENDING 直接返回，不再比对金额，也不重复入账。
        var again = service.markPaid(topup.id(), "alipay-tx-2", new BigDecimal("9.99"));
        assertEquals(BffTopup.Status.PAID, again.status());
        assertEquals(0, wallets().wallet("acct-amt").balance().compareTo(new BigDecimal("5.00")));
    }
}
