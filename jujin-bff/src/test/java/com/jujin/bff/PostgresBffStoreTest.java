package com.jujin.bff;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class PostgresBffStoreTest {

    private static BffPg pg;

    @BeforeAll
    static void connect() throws Exception {
        String url = System.getenv("BFF_TEST_PG_URL");
        Assumptions.assumeTrue(url != null && !url.isBlank(),
            "设置 BFF_TEST_PG_URL 才运行 PostgreSQL 集成测试");
        pg = new BffPg(url,
            System.getenv().getOrDefault("BFF_TEST_PG_USER", "dzb"),
            System.getenv().getOrDefault("BFF_TEST_PG_PASSWORD", ""));
        pg.initSchema();
    }

    @Test
    void walletIsTransactionalAndReferenceIdempotent() throws Exception {
        var store = new PostgresBffWalletStore(pg);
        String account = "bff-test-" + UUID.randomUUID();
        store.credit(account, new BigDecimal("10.00"), "topup-1");
        store.credit(account, new BigDecimal("10.00"), "topup-1");
        assertEquals(0, new BigDecimal("10.00").compareTo(store.wallet(account).balance()));

        store.debit(account, new BigDecimal("3.25"), "turn-1");
        store.debit(account, new BigDecimal("3.25"), "turn-1");
        assertEquals(0, new BigDecimal("6.75").compareTo(store.wallet(account).balance()));
        assertThrows(BffInsufficientFundsException.class,
            () -> store.debit(account, new BigDecimal("100"), "turn-2"));
    }

    @Test
    void billCreateSettleRetryAndRefundAreIdempotent() throws Exception {
        var store = new PostgresBffBillStore(pg);
        String sid = "s-" + UUID.randomUUID();
        var first = store.create("u1", "acct", sid, "t1", new BigDecimal("0.25"), "CNY");
        var again = store.create("u1", "acct", sid, "t1", new BigDecimal("9.99"), "CNY");
        assertEquals(first.id(), again.id());
        var retried = store.retryLater(first.id(), "UPSTREAM", 5,
            Instant.now().plusSeconds(1));
        assertEquals(1, retried.attempts());
        assertEquals(BffBill.Status.PENDING, retried.status());
        var settled = store.settleWithAmount(first.id(), new BigDecimal("0.25"), "CNY");
        assertEquals(BffBill.Status.SETTLED, settled.status());
        var refunded = store.markRefunded(first.id());
        assertEquals(BffBill.Status.REFUNDED, refunded.status());
    }

    @Test
    void usersAuthenticateAndLookupById() throws Exception {
        var store = new PostgresBffUserStore(pg);
        String username = "user-" + UUID.randomUUID();
        String userId = "uid-" + UUID.randomUUID();
        store.add(username, userId, "acct", "secret-1");
        var user = store.authenticate(username, "secret-1");
        assertNotNull(user);
        assertEquals(userId, user.userId());
        assertNull(store.authenticate(username, "wrong"));
        assertEquals(userId, store.findByUserId(userId).userId());
        assertTrue(store.size() >= 1);
    }

    @Test
    void refreshTokensRotateAtomicallyAndMigrationVersionExists() throws Exception {
        try (var c = pg.open(); var st = c.createStatement();
             var rs = st.executeQuery("SELECT COALESCE(MAX(version),0) FROM bff_schema_version")) {
            rs.next();
            assertTrue(rs.getInt(1) >= 3);
        }
        var store = new PostgresBffRefreshTokenStore(pg, 3600);
        String first = store.issue("u1", "acct");
        var rotated = store.rotate(first);
        assertNotNull(rotated);
        assertNotNull(rotated.newToken());
        assertNull(store.rotate(first), "旧 refresh 只能消费一次");
        assertTrue(store.revoke(rotated.newToken()));
    }

    @Test
    void topupCreateAndPaidAreIdempotent() throws Exception {
        var store = new PostgresBffTopupStore(pg);
        String account = "acct-" + UUID.randomUUID();
        var first = store.create(account, new BigDecimal("5.00"), "CNY", "idem-1");
        var again = store.create(account, new BigDecimal("5.00"), "CNY", "idem-1");
        assertEquals(first.id(), again.id());
        assertEquals(BffTopup.Status.PAID,
            store.markPaid(first.id(), "pay-1").status());
        assertEquals(BffTopup.Status.PAID,
            store.markPaid(first.id(), "pay-2").status());
    }
}
