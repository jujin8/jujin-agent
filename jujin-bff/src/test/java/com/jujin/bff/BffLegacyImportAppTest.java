package com.jujin.bff;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.Base64;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class BffLegacyImportAppTest {

    @TempDir Path dir;

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    @Test
    void dryRunThenImportOldPropertiesIdempotently() throws Exception {
        writeProperties();
        var pg = BffTestPg.pg();
        var dry = new BffLegacyImportApp.Importer(dir, pg, true).run();
        assertEquals(1, dry.users());
        assertEquals(1, dry.wallets());
        assertEquals(2, dry.walletTx());
        assertEquals(1, dry.bills());
        assertEquals(1, dry.topups());
        assertEquals(1, dry.refresh());
        assertEquals(0, count(pg, "bff_user"));

        var report = new BffLegacyImportApp.Importer(dir, pg, false).run();
        assertTrue(report.errors().isEmpty(), report.errors().toString());
        assertEquals(1, report.users());
        assertEquals(1, report.wallets());
        assertEquals(2, report.walletTx());

        var users = new PostgresBffUserStore(pg);
        assertNotNull(users.authenticate("alice", "secret-1"));
        assertEquals(0, new BigDecimal("10.00").compareTo(
            new PostgresBffWalletStore(pg).wallet("acct-1").balance()));
        assertEquals("s1", new PostgresBffBillStore(pg).find("s1", "t1").orElseThrow().sessionId());
        assertEquals("topup-1", new PostgresBffTopupStore(pg)
            .find("topup-old").orElseThrow().idempotencyKey());
        assertEquals(1, count(pg, "bff_refresh_token"));

        var again = new BffLegacyImportApp.Importer(dir, pg, false).run();
        assertEquals(0, again.users() + again.wallets() + again.bills() + again.topups());
        assertTrue(again.skipped() >= 4);
    }

    private void writeProperties() throws Exception {
        long now = Instant.now().getEpochSecond();
        Properties users = new Properties();
        users.setProperty("users", "1");
        users.setProperty("user.0.username", "alice");
        users.setProperty("user.0.userId", "u1");
        users.setProperty("user.0.accountId", "acct-1");
        users.setProperty("user.0.password", BffPassword.hash("secret-1"));
        store("users.properties", users);

        String encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("acct-1".getBytes(StandardCharsets.UTF_8));
        String updated = Instant.now().minusSeconds(60).toString();
        Properties wallet = new Properties();
        wallet.setProperty("accounts", "1");
        wallet.setProperty("account.0.key", encoded);
        wallet.setProperty("account.0.balance", "10.00");
        wallet.setProperty("account.0.updatedAt", updated);
        wallet.setProperty("account.0.tx.count", "2");
        wallet.setProperty("account.0.tx.0.id", "tx-1");
        wallet.setProperty("account.0.tx.0.type", "CREDIT");
        wallet.setProperty("account.0.tx.0.amount", "12.00");
        wallet.setProperty("account.0.tx.0.balanceAfter", "12.00");
        wallet.setProperty("account.0.tx.0.reference", "seed");
        wallet.setProperty("account.0.tx.0.createdAt", updated);
        wallet.setProperty("account.0.tx.1.id", "tx-2");
        wallet.setProperty("account.0.tx.1.type", "DEBIT");
        wallet.setProperty("account.0.tx.1.amount", "2.00");
        wallet.setProperty("account.0.tx.1.balanceAfter", "10.00");
        wallet.setProperty("account.0.tx.1.reference", "spend");
        wallet.setProperty("account.0.tx.1.createdAt", Instant.now().minusSeconds(30).toString());
        store("wallet.properties", wallet);

        Properties bills = new Properties();
        bills.setProperty("bills", "1");
        bills.setProperty("bill.0.id", "b1");
        bills.setProperty("bill.0.userId", "u1");
        bills.setProperty("bill.0.accountId", "acct-1");
        bills.setProperty("bill.0.sessionId", "s1");
        bills.setProperty("bill.0.turnId", "t1");
        bills.setProperty("bill.0.amount", "0.25");
        bills.setProperty("bill.0.currency", "CNY");
        bills.setProperty("bill.0.status", "SETTLED");
        bills.setProperty("bill.0.createdAt", updated);
        bills.setProperty("bill.0.attempts", "0");
        store("bills.properties", bills);

        Properties topups = new Properties();
        topups.setProperty("topups", "1");
        topups.setProperty("topup.0.id", "topup-old");
        topups.setProperty("topup.0.accountId", "acct-1");
        topups.setProperty("topup.0.amount", "5.00");
        topups.setProperty("topup.0.currency", "CNY");
        topups.setProperty("topup.0.status", "PAID");
        topups.setProperty("topup.0.idempotencyKey", "topup-1");
        topups.setProperty("topup.0.providerRef", "pay-1");
        topups.setProperty("topup.0.createdAt", updated);
        topups.setProperty("topup.0.paidAt", updated);
        store("topups.properties", topups);

        Properties refresh = new Properties();
        String hash = "a".repeat(64);
        refresh.setProperty("token." + hash + ".userId", "u1");
        refresh.setProperty("token." + hash + ".accountId", "acct-1");
        refresh.setProperty("token." + hash + ".expiresAt", Long.toString(now + 3600));
        store("refresh-tokens.properties", refresh);
    }

    private void store(String name, Properties properties) throws Exception {
        try (var writer = Files.newBufferedWriter(dir.resolve(name), StandardCharsets.UTF_8)) {
            properties.store(writer, null);
        }
    }

    private static int count(BffPg pg, String table) throws Exception {
        try (Connection c = pg.open(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
