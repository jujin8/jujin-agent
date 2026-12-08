package com.jujin.bff;

import com.jujin.bff.model.BffBill;
import com.jujin.bff.billing.BffBillingClient;
import com.jujin.bff.billing.BffBillingService;
import com.jujin.bff.storage.postgres.BffPostgresBillStore;
import com.jujin.bff.storage.postgres.BffPostgresWalletStore;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BffBillingRetryTest {

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    @Test
    void transientFailureSchedulesBackoffAndLaterSettles(@TempDir Path dir) throws Exception {
        var wallet = new BffPostgresWalletStore(BffTestPg.pg());
        wallet.credit("acct", new BigDecimal("10.00"), "seed");
        var bills = new BffPostgresBillStore(BffTestPg.pg());
        var status = new AtomicInteger(500);
        var body = new AtomicReference<>("{}");
        var calls = new AtomicInteger();
        var service = new BffBillingService(bills, wallet, (u, a, s, t) -> {
            calls.incrementAndGet();
            return new BffBillingClient.CloudBill(status.get(), body.get());
        });

        var bill = service.recordPending("u1", "acct", "s1", "t1");
        var first = service.reconcileAll();
        assertEquals(1, first.checked());
        assertEquals(1, first.pending());
        var retried = bills.findById(bill.id()).orElseThrow();
        assertEquals(1, retried.attempts());
        assertNotNull(retried.nextAttemptAt());
        assertEquals("CLOUD_HTTP_500", retried.lastError());

        // 未到期不重复请求
        var second = service.reconcileAll();
        assertEquals(0, second.checked());
        assertEquals(1, calls.get());

        // 模拟退避到期，再成功结算
        bills.retryLater(bill.id(), "forced", 5, Instant.now().minusSeconds(1));
        status.set(200);
        body.set("{\"billing\":{\"amount\":\"0.25\",\"currency\":\"CNY\"}}");
        var third = service.reconcileAll();
        assertEquals(1, third.settled());
        assertEquals(BffBill.Status.SETTLED, bills.findById(bill.id()).orElseThrow().status());
        assertEquals(0, new BigDecimal("9.75").compareTo(wallet.wallet("acct").balance()));
    }

    @Test
    void refundIsIdempotentAndCreditsOnlyOnce(@TempDir Path dir) throws Exception {
        var wallet = new BffPostgresWalletStore(BffTestPg.pg());
        wallet.credit("acct", new BigDecimal("10.00"), "seed");
        var bills = new BffPostgresBillStore(BffTestPg.pg());
        var service = new BffBillingService(bills, wallet, null);
        var bill = bills.create("u1", "acct", "s1", "t1", new BigDecimal("0.25"), "CNY");
        bills.settle(bill.id());

        service.refund("acct", bill.id());
        service.refund("acct", bill.id());

        assertEquals(BffBill.Status.REFUNDED, bills.findById(bill.id()).orElseThrow().status());
        assertEquals(0, new BigDecimal("10.25").compareTo(wallet.wallet("acct").balance()));
    }
}
