package com.jujin.bff;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

/** BFF PostgreSQL 连接与最小 schema 初始化；每操作短连接，事务由各 store 控制。 */
final class BffPg implements AutoCloseable {

    private final String url;
    private final String username;
    private final String password;

    BffPg(String url, String username, String password) throws IOException {
        if (url == null || url.isBlank()) throw new IOException("BFF_DB_URL 未配置");
        this.url = url;
        this.username = username == null ? "" : username;
        this.password = password == null ? "" : password;
        try {
            Class.forName("org.postgresql.Driver");
        } catch (ClassNotFoundException e) {
            throw new IOException("缺少 PostgreSQL JDBC 驱动", e);
        }
    }

    Connection open() throws SQLException {
        return DriverManager.getConnection(url, username, password);
    }

    private record Migration(int version, String[] statements) {}

    private static final java.util.List<Migration> MIGRATIONS = java.util.List.of(
        new Migration(1, new String[]{
            "CREATE TABLE IF NOT EXISTS bff_wallet (" +
                "account_id TEXT PRIMARY KEY," +
                "currency TEXT NOT NULL DEFAULT 'CNY'," +
                "balance NUMERIC(20,8) NOT NULL DEFAULT 0," +
                "updated_at TIMESTAMPTZ NOT NULL DEFAULT now())",
            "CREATE TABLE IF NOT EXISTS bff_wallet_tx (" +
                "id TEXT PRIMARY KEY," +
                "account_id TEXT NOT NULL," +
                "type TEXT NOT NULL," +
                "amount NUMERIC(20,8) NOT NULL," +
                "currency TEXT NOT NULL," +
                "balance_after NUMERIC(20,8) NOT NULL," +
                "reference TEXT," +
                "created_at TIMESTAMPTZ NOT NULL)",
            "CREATE UNIQUE INDEX IF NOT EXISTS uq_bff_wallet_tx_ref " +
                "ON bff_wallet_tx(account_id, reference) WHERE reference IS NOT NULL AND reference <> ''",
            "CREATE TABLE IF NOT EXISTS bff_bill (" +
                "id TEXT PRIMARY KEY," +
                "user_id TEXT NOT NULL," +
                "account_id TEXT NOT NULL," +
                "session_id TEXT NOT NULL," +
                "turn_id TEXT NOT NULL," +
                "amount NUMERIC(20,8) NOT NULL DEFAULT 0," +
                "currency TEXT NOT NULL DEFAULT 'CNY'," +
                "status TEXT NOT NULL DEFAULT 'PENDING'," +
                "created_at TIMESTAMPTZ NOT NULL," +
                "settled_at TIMESTAMPTZ," +
                "attempts INT NOT NULL DEFAULT 0," +
                "next_attempt_at TIMESTAMPTZ," +
                "last_error TEXT NOT NULL DEFAULT ''," +
                "UNIQUE(session_id, turn_id))",
            "CREATE INDEX IF NOT EXISTS idx_bff_bill_pending " +
                "ON bff_bill(status, next_attempt_at)",
            "CREATE TABLE IF NOT EXISTS bff_topup (" +
                "id TEXT PRIMARY KEY," +
                "account_id TEXT NOT NULL," +
                "amount NUMERIC(20,8) NOT NULL," +
                "currency TEXT NOT NULL DEFAULT 'CNY'," +
                "status TEXT NOT NULL DEFAULT 'PENDING'," +
                "idempotency_key TEXT NOT NULL," +
                "provider_ref TEXT," +
                "created_at TIMESTAMPTZ NOT NULL," +
                "paid_at TIMESTAMPTZ," +
                "UNIQUE(account_id, idempotency_key))"
        }),
        new Migration(2, new String[]{
            "CREATE TABLE IF NOT EXISTS bff_refresh_token (" +
                "token_hash TEXT PRIMARY KEY," +
                "user_id TEXT NOT NULL," +
                "account_id TEXT NOT NULL," +
                "expires_at TIMESTAMPTZ NOT NULL," +
                "created_at TIMESTAMPTZ NOT NULL)"
        }),
        new Migration(3, new String[]{
            "CREATE TABLE IF NOT EXISTS bff_user (" +
                "user_id TEXT PRIMARY KEY," +
                "account_id TEXT NOT NULL," +
                "username TEXT NOT NULL UNIQUE," +
                "password_hash TEXT NOT NULL," +
                "created_at TIMESTAMPTZ NOT NULL)"
        }),
        new Migration(4, new String[]{
            "CREATE INDEX IF NOT EXISTS idx_bff_wallet_tx_account_created " +
                "ON bff_wallet_tx(account_id, created_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_bff_bill_account_created " +
                "ON bff_bill(account_id, created_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_bff_topup_account_created " +
                "ON bff_topup(account_id, created_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_bff_refresh_expires " +
                "ON bff_refresh_token(expires_at)",
            "CREATE INDEX IF NOT EXISTS idx_bff_user_account " +
                "ON bff_user(account_id)"
        }),
        new Migration(5, new String[]{
            "CREATE TABLE IF NOT EXISTS bff_login_rate (" +
                "bucket TEXT PRIMARY KEY," +
                "window_start BIGINT NOT NULL," +
                "count INT NOT NULL," +
                "updated_at TIMESTAMPTZ NOT NULL)",
            "CREATE INDEX IF NOT EXISTS idx_bff_login_rate_window " +
                "ON bff_login_rate(window_start)"
        })
    );

    /** 版本化迁移：advisory lock 串行化多副本启动，每个版本单事务提交。 */
    void migrate() throws IOException {
        try (Connection c = open()) {
            c.setAutoCommit(false);
            try {
                try (Statement s = c.createStatement()) {
                    s.execute("CREATE TABLE IF NOT EXISTS bff_schema_version (" +
                        "version INT PRIMARY KEY," +
                        "applied_at TIMESTAMPTZ NOT NULL DEFAULT now())");
                }
                try (var lock = c.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
                    lock.setLong(1, 0x4A554A494EL); // "JUJIN"
                    lock.execute();
                }
                int current;
                try (Statement s = c.createStatement();
                     var rs = s.executeQuery("SELECT COALESCE(MAX(version),0) FROM bff_schema_version")) {
                    rs.next();
                    current = rs.getInt(1);
                }
                for (Migration m : MIGRATIONS) {
                    if (m.version() <= current) continue;
                    try (Statement s = c.createStatement()) {
                        for (String sql : m.statements()) s.execute(sql);
                    }
                    try (var ps = c.prepareStatement(
                        "INSERT INTO bff_schema_version(version) VALUES (?)")) {
                        ps.setInt(1, m.version());
                        ps.executeUpdate();
                    }
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("执行 BFF 数据库迁移失败", e);
        }
    }

    /** 兼容旧调用；等价于 migrate()。 */
    void initSchema() throws IOException {
        migrate();
    }

    @Override public void close() { }
}
