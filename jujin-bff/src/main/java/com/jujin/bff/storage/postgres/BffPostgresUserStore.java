package com.jujin.bff.storage.postgres;

import com.jujin.bff.security.BffPassword;
import com.jujin.bff.model.BffUser;
import com.jujin.bff.port.BffUserStorePort;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** PostgreSQL 用户目录；密码只存 PBKDF2 哈希。 */
public final class BffPostgresUserStore implements BffUserStorePort {

    private static final String DUMMY_HASH = BffPassword.hash("dummy-password");
    private final BffPostgres db;

    public BffPostgresUserStore(BffPostgres db) throws IOException {
        this.db = db;
        bootstrapIfEmpty();
    }

    @Override public BffUser authenticate(String username, String password) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT user_id,account_id,username,password_hash FROM bff_user WHERE username=?")) {
            ps.setString(1, username == null ? "" : username);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    BffPassword.matches(password, DUMMY_HASH);
                    return null;
                }
                String hash = rs.getString("password_hash");
                return BffPassword.matches(password, hash) ? map(rs) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取用户失败", e);
        }
    }

    @Override public BffUser findByUserId(String userId) {
        if (userId == null || userId.isBlank()) return null;
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT user_id,account_id,username,password_hash FROM bff_user WHERE user_id=?")) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? map(rs) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取用户失败", e);
        }
    }

    @Override public void add(String username, String userId, String accountId, String password)
            throws IOException {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "INSERT INTO bff_user(user_id,account_id,username,password_hash,created_at) " +
                     "VALUES (?,?,?,?,?) ON CONFLICT (username) DO UPDATE SET " +
                     "user_id=EXCLUDED.user_id,account_id=EXCLUDED.account_id," +
                     "password_hash=EXCLUDED.password_hash")) {
            ps.setString(1, userId);
            ps.setString(2, accountId);
            ps.setString(3, username);
            ps.setString(4, BffPassword.hash(password));
            ps.setTimestamp(5, java.sql.Timestamp.from(java.time.Instant.now()));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("写入用户失败", e);
        }
    }

    @Override public int size() {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM bff_user");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new IllegalStateException("读取用户数量失败", e);
        }
    }

    private void bootstrapIfEmpty() throws IOException {
        if (size() > 0) return;
        String username = System.getenv("BFF_BOOTSTRAP_USER");
        String password = System.getenv("BFF_BOOTSTRAP_PASSWORD");
        if (username == null || username.isBlank() || password == null || password.isBlank()) return;
        String account = System.getenv().getOrDefault("BFF_BOOTSTRAP_ACCOUNT", username);
        add(username.strip(), "user-" + username.strip(), account.strip(), password);
    }

    private static BffUser map(ResultSet rs) throws SQLException {
        return new BffUser(rs.getString("user_id"), rs.getString("account_id"),
            rs.getString("username"), rs.getString("password_hash"));
    }
}
