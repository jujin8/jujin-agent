package com.jujin.bff;

import java.io.IOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;

/**
 * 一次性把旧 BFF Properties 导入 PostgreSQL。工具只供迁移窗口使用：
 * {@code --dry-run} 只校验并统计，正式运行也不覆盖已有行（ON CONFLICT DO NOTHING）。
 */
public final class BffLegacyImportApp {

    private BffLegacyImportApp() {}

    public static void main(String[] args) throws Exception {
        Path dir = null;
        boolean dryRun = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--bff-dir" -> dir = Path.of(args[++i]);
                case "--dry-run" -> dryRun = true;
                default -> throw new IllegalArgumentException(
                    "用法: --bff-dir <旧 BFF 数据目录> [--dry-run]");
            }
        }
        if (dir == null) {
            String configured = System.getenv("BFF_DATA_DIR");
            dir = configured == null || configured.isBlank()
                ? Path.of(System.getProperty("user.home"), ".jujin-bff") : Path.of(configured);
        }
        String url = System.getenv("BFF_DB_URL");
        if (url == null || url.isBlank()) throw new IllegalStateException("BFF_DB_URL 未配置");
        var db = new BffPg(url, System.getenv("BFF_DB_USERNAME"), System.getenv("BFF_DB_PASSWORD"));
        db.migrate();
        var report = new Importer(dir, db, dryRun).run();
        System.out.printf("bff legacy import%s: users=%d wallets=%d walletTx=%d "
                + "bills=%d topups=%d refresh=%d skipped=%d errors=%d%n",
            dryRun ? " (dry-run)" : "", report.users(), report.wallets(), report.walletTx(),
            report.bills(), report.topups(), report.refresh(), report.skipped(),
            report.errors().size());
        for (String error : report.errors()) System.out.println("  " + error);
        if (!report.errors().isEmpty()) System.exit(2);
    }

    record Report(int users, int wallets, int walletTx, int bills, int topups, int refresh,
                  int skipped, List<String> errors) {}

    static final class Importer {
        private final Path dir;
        private final BffPg db;
        private final boolean dryRun;
        private final List<String> errors = new ArrayList<>();
        private int users, wallets, walletTx, bills, topups, refresh, skipped;

        Importer(Path dir, BffPg db, boolean dryRun) {
            this.dir = dir;
            this.db = db;
            this.dryRun = dryRun;
        }

        Report run() throws IOException {
            importUsers();
            importWallets();
            importBills();
            importTopups();
            importRefreshTokens();
            return new Report(users, wallets, walletTx, bills, topups, refresh, skipped,
                List.copyOf(errors));
        }

        private void importUsers() throws IOException {
            Properties p = load("users.properties");
            if (p == null) return;
            int count = number(p, "users");
            try (Connection c = db.open()) {
                for (int i = 0; i < count; i++) {
                    String username = p.getProperty("user." + i + ".username");
                    String userId = p.getProperty("user." + i + ".userId");
                    String accountId = p.getProperty("user." + i + ".accountId");
                    String passwordHash = p.getProperty("user." + i + ".password");
                    if (blank(username) || blank(userId) || blank(accountId) || blank(passwordHash)) {
                        error("users.properties: user." + i + " 字段不完整");
                        continue;
                    }
                    if (dryRun || insertUser(c, userId, accountId, username, passwordHash)) {
                        users++;
                    } else {
                        skipped++;
                    }
                }
            } catch (SQLException e) {
                throw new IOException("导入 users.properties 失败", e);
            }
        }

        private void importWallets() throws IOException {
            Properties p = load("wallet.properties");
            if (p == null) return;
            int count = number(p, "accounts");
            try (Connection c = db.open()) {
                for (int i = 0; i < count; i++) {
                    String encoded = p.getProperty("account." + i + ".key", "");
                    if (encoded.isBlank()) continue;
                    String accountId;
                    try {
                        accountId = new String(Base64.getUrlDecoder().decode(encoded),
                            StandardCharsets.UTF_8);
                    } catch (IllegalArgumentException e) {
                        error("wallet.properties: account." + i + " key 非法");
                        continue;
                    }
                    BigDecimal balance = decimal(p, "account." + i + ".balance");
                    Instant updated = instant(p, "account." + i + ".updatedAt");
                    if (balance == null || updated == null) {
                        error("wallet.properties: account." + i + " balance/updatedAt 非法");
                        continue;
                    }
                    int txCount = number(p, "account." + i + ".tx.count");
                    List<Tx> txs = new ArrayList<>();
                    boolean bad = false;
                    for (int t = 0; t < txCount; t++) {
                        String prefix = "account." + i + ".tx." + t + ".";
                        String id = p.getProperty(prefix + "id");
                        String type = p.getProperty(prefix + "type");
                        BigDecimal amount = decimal(p, prefix + "amount");
                        BigDecimal after = decimal(p, prefix + "balanceAfter");
                        Instant createdAt = instant(p, prefix + "createdAt");
                        if (blank(id) || blank(type) || amount == null || after == null
                                || createdAt == null) {
                            error("wallet.properties: account." + i + " tx." + t + " 字段不完整");
                            bad = true;
                            break;
                        }
                        txs.add(new Tx(id, accountId, type, amount, after,
                            p.getProperty(prefix + "reference", ""), createdAt));
                    }
                    if (bad) continue;
                    if (!txs.isEmpty()
                            && txs.getLast().balanceAfter().compareTo(balance) != 0) {
                        error("wallet.properties: account." + i + " 余额与最后一笔流水不一致");
                        continue;
                    }
                    if (dryRun || insertWallet(c, accountId, balance, updated, txs)) {
                        wallets++;
                        walletTx += txs.size();
                    } else {
                        skipped++;
                    }
                }
            } catch (SQLException e) {
                throw new IOException("导入 wallet.properties 失败", e);
            }
        }

        private void importBills() throws IOException {
            Properties p = load("bills.properties");
            if (p == null) return;
            int count = number(p, "bills");
            try (Connection c = db.open()) {
                for (int i = 0; i < count; i++) {
                    String prefix = "bill." + i + ".";
                    String id = p.getProperty(prefix + "id");
                    if (blank(id)) continue;
                    Instant createdAt = instant(p, prefix + "createdAt");
                    if (createdAt == null) {
                        error("bills.properties: " + id + " createdAt 非法");
                        continue;
                    }
                    try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO bff_bill(id,user_id,account_id,session_id,turn_id,amount," +
                            "currency,status,created_at,settled_at,attempts,next_attempt_at," +
                            "last_error) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?) " +
                            "ON CONFLICT DO NOTHING")) {
                        ps.setString(1, id);
                        ps.setString(2, p.getProperty(prefix + "userId"));
                        ps.setString(3, p.getProperty(prefix + "accountId"));
                        ps.setString(4, p.getProperty(prefix + "sessionId"));
                        ps.setString(5, p.getProperty(prefix + "turnId"));
                        ps.setBigDecimal(6, decimal(p, prefix + "amount"));
                        ps.setString(7, p.getProperty(prefix + "currency", "CNY"));
                        ps.setString(8, p.getProperty(prefix + "status", "PENDING"));
                        ps.setTimestamp(9, Timestamp.from(createdAt));
                        ps.setTimestamp(10, timestamp(p, prefix + "settledAt"));
                        ps.setInt(11, number(p, prefix + "attempts"));
                        ps.setTimestamp(12, timestamp(p, prefix + "nextAttemptAt"));
                        ps.setString(13, p.getProperty(prefix + "lastError", ""));
                        if (dryRun || ps.executeUpdate() > 0) bills++;
                        else skipped++;
                    } catch (SQLException e) {
                        error("bills.properties: " + id + " 导入失败: " + e.getMessage());
                    }
                }
            } catch (SQLException e) {
                throw new IOException("导入 bills.properties 失败", e);
            }
        }

        private void importTopups() throws IOException {
            Properties p = load("topups.properties");
            if (p == null) return;
            int count = number(p, "topups");
            try (Connection c = db.open()) {
                for (int i = 0; i < count; i++) {
                    String prefix = "topup." + i + ".";
                    String id = p.getProperty(prefix + "id");
                    if (blank(id)) continue;
                    Instant createdAt = instant(p, prefix + "createdAt");
                    if (createdAt == null) {
                        error("topups.properties: " + id + " createdAt 非法");
                        continue;
                    }
                    try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO bff_topup(id,account_id,amount,currency,status," +
                            "idempotency_key,provider_ref,created_at,paid_at) " +
                            "VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING")) {
                        ps.setString(1, id);
                        ps.setString(2, p.getProperty(prefix + "accountId"));
                        ps.setBigDecimal(3, decimal(p, prefix + "amount"));
                        ps.setString(4, p.getProperty(prefix + "currency", "CNY"));
                        ps.setString(5, p.getProperty(prefix + "status", "PENDING"));
                        ps.setString(6, p.getProperty(prefix + "idempotencyKey", ""));
                        ps.setString(7, p.getProperty(prefix + "providerRef"));
                        ps.setTimestamp(8, Timestamp.from(createdAt));
                        ps.setTimestamp(9, timestamp(p, prefix + "paidAt"));
                        if (dryRun || ps.executeUpdate() > 0) topups++;
                        else skipped++;
                    } catch (SQLException e) {
                        error("topups.properties: " + id + " 导入失败: " + e.getMessage());
                    }
                }
            } catch (SQLException e) {
                throw new IOException("导入 topups.properties 失败", e);
            }
        }

        private void importRefreshTokens() throws IOException {
            Properties p = load("refresh-tokens.properties");
            if (p == null) return;
            long now = Instant.now().getEpochSecond();
            try (Connection c = db.open()) {
                for (String key : p.stringPropertyNames()) {
                    if (!key.startsWith("token.") || !key.endsWith(".userId")) continue;
                    String hash = key.substring("token.".length(), key.length() - ".userId".length());
                    long expires = numberLong(p, "token." + hash + ".expiresAt");
                    if (expires <= now) {
                        skipped++;
                        continue;
                    }
                    String userId = p.getProperty(key, "");
                    String accountId = p.getProperty("token." + hash + ".accountId", "");
                    if (blank(userId) || blank(accountId)) {
                        error("refresh-tokens.properties: " + hash + " 字段不完整");
                        continue;
                    }
                    try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO bff_refresh_token(token_hash,user_id,account_id," +
                            "expires_at,created_at) VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING")) {
                        ps.setString(1, hash);
                        ps.setString(2, userId);
                        ps.setString(3, accountId);
                        ps.setTimestamp(4, Timestamp.from(Instant.ofEpochSecond(expires)));
                        ps.setTimestamp(5, Timestamp.from(Instant.now()));
                        if (dryRun || ps.executeUpdate() > 0) refresh++;
                        else skipped++;
                    } catch (SQLException e) {
                        error("refresh-tokens.properties: " + hash + " 导入失败: " + e.getMessage());
                    }
                }
            } catch (SQLException e) {
                throw new IOException("导入 refresh-tokens.properties 失败", e);
            }
        }

        private Properties load(String name) throws IOException {
            Path file = dir.resolve(name);
            if (!Files.isRegularFile(file)) return null;
            var p = new Properties();
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                p.load(r);
            }
            return p;
        }

        private boolean insertUser(Connection c, String userId, String accountId,
                                   String username, String passwordHash) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO bff_user(user_id,account_id,username,password_hash,created_at) " +
                    "VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING")) {
                ps.setString(1, userId);
                ps.setString(2, accountId);
                ps.setString(3, username);
                ps.setString(4, passwordHash);
                ps.setTimestamp(5, Timestamp.from(Instant.now()));
                return ps.executeUpdate() > 0;
            }
        }

        private boolean insertWallet(Connection c, String accountId, BigDecimal balance,
                                     Instant updated, List<Tx> txs) throws SQLException {
            c.setAutoCommit(false);
            try {
                try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO bff_wallet(account_id,currency,balance,updated_at) " +
                        "VALUES (?,'CNY',?,?) ON CONFLICT DO NOTHING")) {
                    ps.setString(1, accountId);
                    ps.setBigDecimal(2, balance);
                    ps.setTimestamp(3, Timestamp.from(updated));
                    if (ps.executeUpdate() == 0) {
                        c.rollback();
                        return false;
                    }
                }
                for (Tx tx : txs) {
                    try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO bff_wallet_tx(id,account_id,type,amount,currency," +
                            "balance_after,reference,created_at) VALUES (?,?,?,?,?,?,?,?) " +
                            "ON CONFLICT DO NOTHING")) {
                        ps.setString(1, tx.id());
                        ps.setString(2, tx.accountId());
                        ps.setString(3, tx.type());
                        ps.setBigDecimal(4, tx.amount());
                        ps.setString(5, "CNY");
                        ps.setBigDecimal(6, tx.balanceAfter());
                        ps.setString(7, tx.reference().isBlank() ? null : tx.reference());
                        ps.setTimestamp(8, Timestamp.from(tx.createdAt()));
                        ps.executeUpdate();
                    }
                }
                c.commit();
                return true;
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }

        private void error(String message) {
            if (errors.size() < 50) errors.add(message);
        }

        private record Tx(String id, String accountId, String type, BigDecimal amount,
                          BigDecimal balanceAfter, String reference, Instant createdAt) {}
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static int number(Properties p, String key) {
        try {
            return Integer.parseInt(p.getProperty(key, "0").trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static long numberLong(Properties p, String key) {
        try {
            return Long.parseLong(p.getProperty(key, "0").trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static BigDecimal decimal(Properties p, String key) {
        try {
            return new BigDecimal(p.getProperty(key, "0").trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Instant instant(Properties p, String key) {
        try {
            String value = p.getProperty(key);
            return value == null ? null : Instant.parse(value.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Timestamp timestamp(Properties p, String key) {
        Instant instant = instant(p, key);
        return instant == null ? null : Timestamp.from(instant);
    }
}
