package com.jujin.bff.storage.postgres;

import com.jujin.bff.port.BffPaymentEventPort;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** PostgreSQL 回调事件账本：主键冲突即重复，处理中不重复执行。 */
public final class BffPostgresPaymentEventStore implements BffPaymentEventPort {

    /**
     * CLAIMED 接管窗口：进程 claim 后崩溃时，渠道重试要等到这个时间之后才能重新处理，
     * 否则永远 IN_PROGRESS → 500。
     */
    private static final java.time.Duration CLAIM_TTL = java.time.Duration.ofMinutes(5);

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
            // 崩溃接管：旧 CLAIMED 超过 TTL 后原子改 received_at，重新交给本次请求处理。
            try (PreparedStatement ps = c.prepareStatement(
                "UPDATE bff_payment_event SET received_at=now() " +
                    "WHERE provider=? AND event_id=? AND status='CLAIMED' AND received_at < ?")) {
                ps.setString(1, provider);
                ps.setString(2, eventId);
                ps.setTimestamp(3, java.sql.Timestamp.from(
                    java.time.Instant.now().minus(CLAIM_TTL)));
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

    @Override public int purgeStaleClaimsBefore(java.time.Instant cutoff) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "DELETE FROM bff_payment_event WHERE status='CLAIMED' AND received_at < ?")) {
            ps.setTimestamp(1, java.sql.Timestamp.from(cutoff));
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("回调事件陈旧 claim 清理失败", e);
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
