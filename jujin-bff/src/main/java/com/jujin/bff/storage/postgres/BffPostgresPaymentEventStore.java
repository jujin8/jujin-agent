package com.jujin.bff.storage.postgres;

import com.jujin.bff.port.BffPaymentEventPort;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** PostgreSQL 回调事件账本：主键冲突即重复，处理中不重复执行。 */
public final class BffPostgresPaymentEventStore implements BffPaymentEventPort {

    private static final String CLAIM_TTL_KEY = "BFF_PAYMENT_EVENT_CLAIM_TTL_SECONDS";
    private static final Duration DEFAULT_CLAIM_TTL = Duration.ofMinutes(5);

    private final BffPostgres db;
    private final Duration claimTtl;

    public BffPostgresPaymentEventStore(BffPostgres db) {
        this(db, defaultClaimTtl());
    }

    /** 测试用：指定 CLAIMED 接管窗口。 */
    BffPostgresPaymentEventStore(BffPostgres db, Duration claimTtl) {
        this.db = db;
        this.claimTtl = claimTtl == null || claimTtl.isNegative() || claimTtl.isZero()
            ? DEFAULT_CLAIM_TTL : claimTtl;
    }

    private static Duration defaultClaimTtl() {
        String raw = System.getProperty(CLAIM_TTL_KEY);
        if (raw == null || raw.isBlank()) raw = System.getenv(CLAIM_TTL_KEY);
        if (raw == null || raw.isBlank()) return DEFAULT_CLAIM_TTL;
        try {
            long seconds = Long.parseLong(raw.strip());
            return seconds > 0 ? Duration.ofSeconds(seconds) : DEFAULT_CLAIM_TTL;
        } catch (NumberFormatException e) {
            return DEFAULT_CLAIM_TTL;
        }
    }

    @Override public ClaimResult claim(String provider, String eventId, String eventType) {
        try (Connection c = db.open()) {
            for (int attempt = 0; attempt < 3; attempt++) {
                if (archived(c, provider, eventId)) {
                    return new ClaimResult(Claim.PROCESSED, null);
                }
                String token = UUID.randomUUID().toString();
                try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO bff_payment_event(provider,event_id,event_type,status,claim_token) " +
                        "VALUES (?,?,?,'CLAIMED',?) ON CONFLICT (provider,event_id) DO NOTHING")) {
                    ps.setString(1, provider);
                    ps.setString(2, eventId);
                    ps.setString(3, eventType == null ? "" : eventType);
                    ps.setString(4, token);
                    if (ps.executeUpdate() == 1) {
                        // 覆盖“查归档 → 归档移动并发发生 → 插入成功”的竞态：
                        // 先删掉本次刚插入的 CLAIMED，再按已处理返回。
                        if (archived(c, provider, eventId)) {
                            deleteClaimed(c, provider, eventId, token);
                            return new ClaimResult(Claim.PROCESSED, null);
                        }
                        return new ClaimResult(Claim.NEW, token);
                    }
                }
                // 崩溃接管：旧 CLAIMED 超过 TTL 后原子改 received_at/claim_token，
                // 重新交给本次请求处理；旧请求的 release 因 token 不匹配不会误删。
                try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE bff_payment_event SET received_at=now(), claim_token=? " +
                        "WHERE provider=? AND event_id=? AND status='CLAIMED' AND received_at < ?")) {
                    ps.setString(1, token);
                    ps.setString(2, provider);
                    ps.setString(3, eventId);
                    ps.setTimestamp(4, java.sql.Timestamp.from(Instant.now().minus(claimTtl)));
                    if (ps.executeUpdate() == 1) return new ClaimResult(Claim.NEW, token);
                }
                try (PreparedStatement ps = c.prepareStatement(
                    "SELECT status FROM bff_payment_event WHERE provider=? AND event_id=?")) {
                    ps.setString(1, provider);
                    ps.setString(2, eventId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) continue; // 并发归档/删除后的极端回退：重试各分支
                        return "PROCESSED".equals(rs.getString("status"))
                            ? new ClaimResult(Claim.PROCESSED, null)
                            : new ClaimResult(Claim.IN_PROGRESS, null);
                    }
                }
            }
            return new ClaimResult(Claim.IN_PROGRESS, null);
        } catch (SQLException e) {
            throw new IllegalStateException("回调事件 claim 失败", e);
        }
    }

    private static boolean archived(Connection c, String provider, String eventId)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
            "SELECT 1 FROM bff_payment_event_archive WHERE provider=? AND event_id=?")) {
            ps.setString(1, provider);
            ps.setString(2, eventId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void deleteClaimed(Connection c, String provider, String eventId, String token)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
            "DELETE FROM bff_payment_event WHERE provider=? AND event_id=? " +
                "AND status='CLAIMED' AND claim_token=?")) {
            ps.setString(1, provider);
            ps.setString(2, eventId);
            ps.setString(3, token);
            ps.executeUpdate();
        }
    }

    @Override public boolean markProcessed(String provider, String eventId, String token) {
        if (token == null || token.isBlank()) return false;
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_payment_event SET status='PROCESSED',processed_at=now()," +
                     "claim_token=NULL WHERE provider=? AND event_id=? " +
                     "AND status='CLAIMED' AND claim_token=?")) {
            ps.setString(1, provider);
            ps.setString(2, eventId);
            ps.setString(3, token);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("回调事件标记完成失败", e);
        }
    }

    @Override public int archiveProcessedBefore(Instant cutoff) {
        try (Connection c = db.open()) {
            c.setAutoCommit(false);
            try {
                int moved;
                try (PreparedStatement ps = c.prepareStatement(
                    "WITH moved AS (" +
                        "DELETE FROM bff_payment_event WHERE status='PROCESSED' " +
                        "AND processed_at < ? " +
                        "RETURNING provider, event_id, event_type, processed_at" +
                    "), ins AS (" +
                        "INSERT INTO bff_payment_event_archive" +
                        "(provider, event_id, event_type, processed_at) " +
                        "SELECT provider, event_id, event_type, processed_at FROM moved " +
                        "ON CONFLICT (provider, event_id) DO NOTHING RETURNING 1" +
                    ") SELECT (SELECT count(*) FROM moved)")) {
                    ps.setTimestamp(1, java.sql.Timestamp.from(cutoff));
                    try (ResultSet rs = ps.executeQuery()) {
                        moved = rs.next() ? rs.getInt(1) : 0;
                    }
                }
                c.commit();
                return moved;
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("回调事件归档失败", e);
        }
    }

    @Override public int purgeStaleClaimsBefore(Instant cutoff) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "DELETE FROM bff_payment_event WHERE status='CLAIMED' AND received_at < ?")) {
            ps.setTimestamp(1, java.sql.Timestamp.from(cutoff));
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("回调事件陈旧 claim 清理失败", e);
        }
    }

    @Override public void release(String provider, String eventId, String token) {
        if (token == null || token.isBlank()) return;
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "DELETE FROM bff_payment_event WHERE provider=? AND event_id=? " +
                     "AND status='CLAIMED' AND claim_token=?")) {
            ps.setString(1, provider);
            ps.setString(2, eventId);
            ps.setString(3, token);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("回调事件释放失败", e);
        }
    }
}
