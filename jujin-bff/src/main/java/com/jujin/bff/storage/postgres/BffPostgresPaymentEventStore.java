package com.jujin.bff.storage.postgres;

import com.jujin.bff.port.BffPaymentEventPort;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** PostgreSQL 回调事件账本：主键冲突即重复，处理中不重复执行。 */
public final class BffPostgresPaymentEventStore implements BffPaymentEventPort {

    private final BffPostgres db;

    public BffPostgresPaymentEventStore(BffPostgres db) { this.db = db; }

    @Override public Claim claim(String provider, String eventId, String eventType) {
        try (Connection c = db.open()) {
            try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO bff_payment_event(provider,event_id,event_type,status) " +
                    "VALUES (?,?,?,'CLAIMED') ON CONFLICT (provider,event_id) DO NOTHING")) {
                ps.setString(1, provider);
                ps.setString(2, eventId);
                ps.setString(3, eventType == null ? "" : eventType);
                if (ps.executeUpdate() == 1) return Claim.NEW;
            }
            try (PreparedStatement ps = c.prepareStatement(
                "SELECT status FROM bff_payment_event WHERE provider=? AND event_id=?")) {
                ps.setString(1, provider);
                ps.setString(2, eventId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return Claim.NEW; // 并发删除后的极端回退
                    return "PROCESSED".equals(rs.getString("status"))
                        ? Claim.PROCESSED : Claim.IN_PROGRESS;
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("回调事件 claim 失败", e);
        }
    }

    @Override public void markProcessed(String provider, String eventId) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_payment_event SET status='PROCESSED',processed_at=now() " +
                     "WHERE provider=? AND event_id=?")) {
            ps.setString(1, provider);
            ps.setString(2, eventId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("回调事件标记完成失败", e);
        }
    }

    @Override public int purgeProcessedBefore(java.time.Instant cutoff) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "DELETE FROM bff_payment_event WHERE status='PROCESSED' AND processed_at < ?")) {
            ps.setTimestamp(1, java.sql.Timestamp.from(cutoff));
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("回调事件清理失败", e);
        }
    }

    @Override public void release(String provider, String eventId) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "DELETE FROM bff_payment_event WHERE provider=? AND event_id=? " +
                     "AND status='CLAIMED'")) {
            ps.setString(1, provider);
            ps.setString(2, eventId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("回调事件释放失败", e);
        }
    }
}
