package com.jujin.bff.storage.postgres;

import com.jujin.bff.port.BffLoginRateLimiterPort;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;

/**
 * PostgreSQL 固定窗口登录限流：bucket=规范化用户名，每个窗口原子累加。
 * 多副本共享同一行，不会出现副本数放大限额。
 */
public final class BffPostgresLoginRateLimiter implements BffLoginRateLimiterPort {

    private final BffPostgres db;
    private final int limit;

    public BffPostgresLoginRateLimiter(BffPostgres db, int limit) {
        this.db = db;
        this.limit = limit;
    }

    @Override public boolean allow(String usernameKey) {
        if (limit <= 0) return true;
        if (usernameKey == null || usernameKey.isBlank()) return true;
        long window = Instant.now().getEpochSecond() / 60;
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "INSERT INTO bff_login_rate(bucket,window_start,count,updated_at) " +
                     "VALUES (?,?,1,?) " +
                     "ON CONFLICT (bucket) DO UPDATE SET " +
                     "count = CASE WHEN bff_login_rate.window_start = EXCLUDED.window_start " +
                     "THEN bff_login_rate.count + 1 ELSE 1 END, " +
                     "window_start = EXCLUDED.window_start, " +
                     "updated_at = EXCLUDED.updated_at " +
                     "RETURNING count")) {
            ps.setString(1, usernameKey);
            ps.setLong(2, window);
            ps.setTimestamp(3, Timestamp.from(Instant.now()));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) <= limit;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("登录限流计数失败", e);
        }
    }

    @Override public int purgeBefore(long window) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "DELETE FROM bff_login_rate WHERE window_start < ?")) {
            ps.setLong(1, window);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("清理登录限流计数失败", e);
        }
    }
}
