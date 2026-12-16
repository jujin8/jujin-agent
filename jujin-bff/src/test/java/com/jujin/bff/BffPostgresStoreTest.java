package com.jujin.bff;

import com.jujin.bff.model.BffBill;
import com.jujin.bff.model.BffTopup;
import com.jujin.bff.model.BffInsufficientFundsException;
import com.jujin.bff.storage.postgres.BffPostgres;
import com.jujin.bff.storage.postgres.BffPostgresUserStore;
import com.jujin.bff.storage.postgres.BffPostgresBillStore;
import com.jujin.bff.storage.postgres.BffPostgresWalletStore;
import com.jujin.bff.storage.postgres.BffPostgresTopupStore;
import com.jujin.bff.storage.postgres.BffPostgresRefreshTokenStore;
import com.jujin.bff.storage.postgres.BffPostgresLoginRateLimiter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class BffPostgresStoreTest {

    private BffPostgres pg;

    @BeforeEach
    void connect() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
        pg = BffTestPg.pg();
    }

    @Test
    void walletIsTransactionalAndReferenceIdempotent() throws Exception {
        var store = new BffPostgresWalletStore(pg);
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
        var store = new BffPostgresBillStore(pg);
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

        // 并发/迟到写入不能把已退款账单改回 SETTLED/PENDING。
        var lateSettle = store.settleWithAmount(first.id(), new BigDecimal("9.99"), "CNY");
        assertEquals(BffBill.Status.REFUNDED, lateSettle.status());
        var lateRetry = store.retryLater(first.id(), "late", 5, Instant.now());
        assertEquals(BffBill.Status.REFUNDED, lateRetry.status());
        assertEquals(0, new BigDecimal("0.25").compareTo(lateRetry.amount()));
    }

    @Test
    void usersAuthenticateAndLookupById() throws Exception {
        var store = new BffPostgresUserStore(pg);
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
            assertEquals(12, rs.getInt(1));
        }
        try (var c = pg.open(); var st = c.createStatement();
             var rs = st.executeQuery("SELECT COUNT(*) FROM bff_schema_version "
                 + "WHERE checksum IS NULL")) {
            rs.next();
            assertEquals(0, rs.getInt(1), "迁移账本必须带 checksum");
        }
        var store = new BffPostgresRefreshTokenStore(pg, 3600);
        String first = store.issue("u1", "acct");
        var rotated = store.rotate(first);
        assertNotNull(rotated);
        assertNotNull(rotated.newToken());
        assertNull(store.rotate(first), "旧 refresh 只能消费一次");
        assertTrue(store.revoke(rotated.newToken()));
    }

    @Test
    void loginRateLimitIsSharedAcrossInstances() {
        var first = new BffPostgresLoginRateLimiter(pg, 2);
        var second = new BffPostgresLoginRateLimiter(pg, 2);
        assertTrue(first.allow("login:alice"));
        assertTrue(second.allow("login:alice"));
        assertFalse(first.allow("login:alice"), "第三个请求必须被另一个实例共享拒绝");
        assertTrue(second.allow("login:bob"), "不同用户名互不影响");
    }

    @Test
    void expiredRefreshTokensArePurgedButActiveOnesStay() throws Exception {
        try (var c = pg.open(); var ps = c.prepareStatement(
            "INSERT INTO bff_refresh_token(token_hash,user_id,account_id,expires_at,created_at) "
                + "VALUES (?,?,?,?,?)")) {
            for (String[] row : new String[][]{
                {"expired", Timestamp.from(Instant.now().minusSeconds(3600)).toString()},
                {"active", Timestamp.from(Instant.now().plusSeconds(3600)).toString()}}) {
                ps.setString(1, row[0]);
                ps.setString(2, "u1");
                ps.setString(3, "acct");
                ps.setTimestamp(4, Timestamp.valueOf(row[1]));
                ps.setTimestamp(5, Timestamp.from(Instant.now()));
                ps.executeUpdate();
            }
        }
        var store = new BffPostgresRefreshTokenStore(pg, 3600);
        assertEquals(1, store.purgeExpired());
        try (var c = pg.open(); var st = c.createStatement();
             var rs = st.executeQuery("SELECT token_hash FROM bff_refresh_token")) {
            assertTrue(rs.next());
            assertEquals("active", rs.getString(1));
            assertFalse(rs.next());
        }
    }

    @Test
    void topupCreateAndPaidAreIdempotent() throws Exception {
        var store = new BffPostgresTopupStore(pg);
        String account = "acct-" + UUID.randomUUID();
        var first = store.create(account, new BigDecimal("5.00"), "CNY", "idem-1");
        var again = store.create(account, new BigDecimal("5.00"), "CNY", "idem-1");
        assertEquals(first.id(), again.id());
        assertEquals(BffTopup.Status.PAID,
            store.markPaid(first.id(), "pay-1").status());
        assertEquals(BffTopup.Status.PAID,
            store.markPaid(first.id(), "pay-2").status());
    }

    @Test
    void atomicMarkPaidCreditsWalletOnceAndNeverAfterFailed() throws Exception {
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        String account = "acct-" + UUID.randomUUID();
        var paid = topups.create(account, new BigDecimal("5.00"), "CNY", "idem-paid-" + UUID.randomUUID());
        assertEquals(BffTopup.Status.PAID,
            topups.markPaidAndCredit(paid.id(), "pay-1", new BigDecimal("5.00")).status());
        assertEquals(0, new BigDecimal("5.00").compareTo(wallets.wallet(account).balance()));

        // 重复回调：状态已终态，不重复加钱。
        assertEquals(BffTopup.Status.PAID,
            topups.markPaidAndCredit(paid.id(), "pay-2", new BigDecimal("5.00")).status());
        assertEquals(0, new BigDecimal("5.00").compareTo(wallets.wallet(account).balance()));

        // 已失败订单不能被迟到支付回调重新入账。
        String failedAccount = "acct-" + UUID.randomUUID();
        var failed = topups.create(failedAccount, new BigDecimal("7.00"), "CNY",
            "idem-failed-" + UUID.randomUUID());
        assertEquals(BffTopup.Status.FAILED, topups.markFailed(failed.id()).status());
        assertEquals(BffTopup.Status.FAILED,
            topups.markPaidAndCredit(failed.id(), "pay-late", new BigDecimal("7.00")).status());
        assertEquals(0, BigDecimal.ZERO.compareTo(wallets.wallet(failedAccount).balance()));
    }
}
