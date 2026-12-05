package com.jujin.bff;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BffWalletBillStoreTest {

    @Test
    void walletCreditsDebitsIdempotentlyAndPersists(@TempDir Path dir) throws Exception {
        var file = dir.resolve("wallet.properties");
        var store = new BffWalletStore(file);
        store.credit("acct", new BigDecimal("100.00"), "topup-1");
        store.credit("acct", new BigDecimal("100.00"), "topup-1");
        assertEquals(0, new BigDecimal("100.00").compareTo(store.wallet("acct").balance()));

        store.debit("acct", new BigDecimal("30.50"), "turn-1");
        assertEquals(0, new BigDecimal("69.50").compareTo(store.wallet("acct").balance()));
        assertEquals(2, store.transactions("acct", 10).size());
        assertThrows(BffWalletStore.InsufficientFunds.class,
            () -> store.debit("acct", new BigDecimal("1000"), "turn-2"));
        assertThrows(IllegalArgumentException.class,
            () -> store.credit("acct", new BigDecimal("1"), "topup-1"));

        var reloaded = new BffWalletStore(file);
        assertEquals(0, new BigDecimal("69.50").compareTo(reloaded.wallet("acct").balance()));
        assertEquals(2, reloaded.transactions("acct", 10).size());
    }

    @Test
    void billsAreIdempotentByTurnAndSettle(@TempDir Path dir) throws Exception {
        var store = new BffBillStore(dir.resolve("bills.properties"));
        var first = store.create("u1", "acct", "s1", "t1", new BigDecimal("0.25"), "CNY");
        var again = store.create("u1", "acct", "s1", "t1", new BigDecimal("9.99"), "CNY");
        assertEquals(first.id(), again.id());
        assertTrue(store.find("s1", "t1").isPresent());
        assertEquals(BffBill.Status.PENDING, first.status());

        var settled = store.settle(first.id());
        assertEquals(BffBill.Status.SETTLED, settled.status());
        assertNotNull(settled.settledAt());
        assertEquals(1, store.list("acct", 10).size());
        assertTrue(store.list("other", 10).isEmpty());
    }
}
