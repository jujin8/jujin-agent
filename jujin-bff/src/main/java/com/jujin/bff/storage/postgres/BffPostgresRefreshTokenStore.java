package com.jujin.bff.storage.postgres;

import com.jujin.bff.port.BffRefreshTokenStorePort;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;

/** PostgreSQL refresh token：哈希落库，rotate 在事务内 DELETE RETURNING 后签发新 token。 */
public final class BffPostgresRefreshTokenStore implements BffRefreshTokenStorePort {

    private final BffPostgres db;
    private final long ttlSeconds;
    private static final SecureRandom RANDOM = new SecureRandom();

    public BffPostgresRefreshTokenStore(BffPostgres db, long ttlSeconds) {
        this.db = db;
        this.ttlSeconds = Math.max(60, ttlSeconds);
    }

    @Override public String issue(String userId, String accountId) throws IOException {
        String raw = newToken();
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "INSERT INTO bff_refresh_token(token_hash,user_id,account_id,expires_at,created_at) " +
                     "VALUES (?,?,?,?,?)")) {
            ps.setString(1, hash(raw));
            ps.setString(2, userId);
            ps.setString(3, accountId);
            ps.setTimestamp(4, Timestamp.from(
                Instant.now().plusSeconds(ttlSeconds)));
            ps.setTimestamp(5, Timestamp.from(Instant.now()));
            ps.executeUpdate();
            return raw;
        } catch (SQLException e) {
            throw new IOException("签发 refresh token 失败", e);
        }
    }

    @Override public Rotated rotate(String rawToken) throws IOException {
        if (rawToken == null || rawToken.isBlank()) return null;
        try (Connection c = db.open()) {
            c.setAutoCommit(false);
            try {
                String user;
                String account;
                Timestamp expires;
                try (PreparedStatement ps = c.prepareStatement(
                    "DELETE FROM bff_refresh_token WHERE token_hash=? " +
                        "RETURNING user_id,account_id,expires_at")) {
                    ps.setString(1, hash(rawToken));
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            c.rollback();
                            return null;
                        }
                        user = rs.getString("user_id");
                        account = rs.getString("account_id");
                        expires = rs.getTimestamp("expires_at");
                    }
                }
                if (expires == null || expires.toInstant().isBefore(Instant.now())) {
                    c.commit();
                    return null;
                }
                String next = newToken();
                try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO bff_refresh_token(token_hash,user_id,account_id,expires_at,created_at) " +
                        "VALUES (?,?,?,?,?)")) {
                    ps.setString(1, hash(next));
                    ps.setString(2, user);
                    ps.setString(3, account);
                    ps.setTimestamp(4, Timestamp.from(Instant.now().plusSeconds(ttlSeconds)));
                    ps.setTimestamp(5, Timestamp.from(Instant.now()));
                    ps.executeUpdate();
                }
                c.commit();
                return new Rotated(new Session(user, account,
                    Instant.now().getEpochSecond() + ttlSeconds), next);
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("轮换 refresh token 失败", e);
        }
    }

    @Override public int purgeExpired() throws IOException {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "DELETE FROM bff_refresh_token WHERE expires_at < ?")) {
            ps.setTimestamp(1, Timestamp.from(Instant.now()));
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("清理过期 refresh token 失败", e);
        }
    }

    @Override public boolean revoke(String rawToken) throws IOException {
        if (rawToken == null || rawToken.isBlank()) return false;
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "DELETE FROM bff_refresh_token WHERE token_hash=?")) {
            ps.setString(1, hash(rawToken));
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IOException("撤销 refresh token 失败", e);
        }
    }

    private static String newToken() {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("无法计算 refresh token 哈希", e);
        }
    }
}
