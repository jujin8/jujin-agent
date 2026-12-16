package com.jujin.bff.storage.postgres;

import com.jujin.bff.model.BffBill;
import com.jujin.bff.port.BffBillStorePort;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** PostgreSQL 账单：session_id+turn_id 唯一，多副本写入幂等。 */
public final class BffPostgresBillStore implements BffBillStorePort {

    private final BffPostgres db;

    public BffPostgresBillStore(BffPostgres db) { this.db = db; }

    @Override public BffBill create(String userId, String accountId, String sessionId,
                                    String turnId, BigDecimal amount, String currency)
            throws IOException {
        try (Connection c = db.open()) {
            try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO bff_bill(id,user_id,account_id,session_id,turn_id,amount,currency," +
                    "status,created_at,attempts,last_error) VALUES (?,?,?,?,?,?,?, 'PENDING',?,0,'') " +
                    "ON CONFLICT (session_id,turn_id) DO NOTHING")) {
                ps.setString(1, "bill_" + UUID.randomUUID());
                ps.setString(2, userId);
                ps.setString(3, accountId);
                ps.setString(4, sessionId);
                ps.setString(5, turnId);
                ps.setBigDecimal(6, amount);
                ps.setString(7, currency == null ? "CNY" : currency);
                ps.setTimestamp(8, Timestamp.from(Instant.now()));
                ps.executeUpdate();
            }
            return find(c, sessionId, turnId).orElseThrow(() ->
                new IOException("创建账单后读不到记录"));
        } catch (SQLException e) {
            throw new IOException("创建账单失败", e);
        }
    }

    @Override public Optional<BffBill> find(String sessionId, String turnId) {
        try (Connection c = db.open()) {
            return find(c, sessionId, turnId);
        } catch (SQLException e) {
            throw new IllegalStateException("读取账单失败", e);
        }
    }

    @Override public Optional<BffBill> findById(String id) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement("SELECT * FROM bff_bill WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取账单失败", e);
        }
    }

    @Override public BffBill markRefunded(String id) throws IOException {
        // CAS：只有 SETTLED 能迁移到 REFUNDED；并发/重复退款不能覆盖其它状态。
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_bill SET status='REFUNDED',settled_at=? " +
                     "WHERE id=? AND status='SETTLED'")) {
            ps.setTimestamp(1, Timestamp.from(Instant.now()));
            ps.setString(2, id);
            if (ps.executeUpdate() > 0) {
                return findById(id).orElseThrow(() ->
                    new IOException("退款后读不到账单: " + id));
            }
        } catch (SQLException e) {
            throw new IOException("账单退款状态更新失败", e);
        }
        var current = findById(id).orElseThrow(() ->
            new IllegalArgumentException("账单不存在: " + id));
        if (current.status() == BffBill.Status.REFUNDED) return current;
        throw new IllegalStateException(
            "账单 " + id + " 处于 " + current.status() + "，不能标记退款");
    }

    @Override public BffBill settle(String id) throws IOException {
        var bill = findById(id).orElseThrow(() -> new IllegalArgumentException("账单不存在: " + id));
        return settleWithAmount(id, bill.amount(), bill.currency());
    }

    @Override public BffBill settleWithAmount(String id, BigDecimal amount, String currency)
            throws IOException {
        // 状态 CAS：只允许 PENDING/TIMEOUT → SETTLED，不得把已退款/已失败/已结算的账单改回结算。
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_bill SET status='SETTLED',amount=?,currency=COALESCE(?,currency)," +
                     "settled_at=?,next_attempt_at=NULL,last_error='' " +
                     "WHERE id=? AND status IN ('PENDING','TIMEOUT')")) {
            ps.setBigDecimal(1, amount);
            ps.setString(2, currency);
            ps.setTimestamp(3, Timestamp.from(Instant.now()));
            ps.setString(4, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("结算账单失败", e);
        }
        return findById(id).orElseThrow(() -> new IOException("结算后读不到账单: " + id));
    }

    @Override public BffBill markFailed(String id) throws IOException {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_bill SET status='FAILED',settled_at=?,next_attempt_at=NULL WHERE id=?")) {
            ps.setTimestamp(1, Timestamp.from(Instant.now()));
            ps.setString(2, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("标记账单失败失败", e);
        }
        return findById(id).orElseThrow(() -> new IOException("读取失败账单: " + id));
    }

    @Override public BffBill retryLater(String id, String error, int maxAttempts,
                                        Instant nextAttemptAt) throws IOException {
        // 单条 CAS：只推进仍为 PENDING 的账单；attempts 原子 +1，不会覆盖并发结算/退款结果。
        int max = Math.max(1, maxAttempts);
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_bill SET " +
                     "status = CASE WHEN attempts + 1 >= ? THEN 'FAILED' " +
                     "              WHEN status = 'TIMEOUT' THEN 'TIMEOUT' ELSE 'PENDING' END, " +
                     "attempts = attempts + 1, " +
                     "next_attempt_at = CASE WHEN attempts + 1 >= ? THEN NULL " +
                     "                      ELSE CAST(? AS timestamptz) END, " +
                     "last_error = ?, " +
                     "settled_at = CASE WHEN attempts + 1 >= ? " +
                     "                  THEN COALESCE(settled_at, CAST(? AS timestamptz)) " +
                     "                  ELSE settled_at END " +
                     "WHERE id = ? AND status IN ('PENDING','TIMEOUT')")) {
            ps.setInt(1, max);
            ps.setInt(2, max);
            ps.setTimestamp(3, Timestamp.from(nextAttemptAt));
            ps.setString(4, error == null ? "" : error);
            ps.setInt(5, max);
            ps.setTimestamp(6, Timestamp.from(Instant.now()));
            ps.setString(7, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("更新账单重试失败", e);
        }
        return findById(id).orElseThrow(() -> new IOException("读取重试账单失败: " + id));
    }

    @Override public List<BffBill> pending(String accountId) {
        return query("SELECT * FROM bff_bill WHERE account_id=? AND status='PENDING' " +
            "ORDER BY created_at", accountId);
    }

    @Override public List<BffBill> pendingDue(Instant now, int limit) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT * FROM bff_bill WHERE status IN ('PENDING','TIMEOUT') " +
                     "AND (next_attempt_at IS NULL OR next_attempt_at<=?) " +
                     "ORDER BY created_at LIMIT ?")) {
            ps.setTimestamp(1, Timestamp.from(now));
            ps.setInt(2, Math.max(1, limit));
            return collect(ps);
        } catch (SQLException e) {
            throw new IllegalStateException("读取待对账账单失败", e);
        }
    }

    @Override public List<BffBill> pendingDue(String accountId, Instant now, int limit) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT * FROM bff_bill WHERE status IN ('PENDING','TIMEOUT') AND account_id=? " +
                     "AND (next_attempt_at IS NULL OR next_attempt_at<=?) " +
                     "ORDER BY created_at LIMIT ?")) {
            ps.setString(1, accountId);
            ps.setTimestamp(2, Timestamp.from(now));
            ps.setInt(3, Math.max(1, limit));
            return collect(ps);
        } catch (SQLException e) {
            throw new IllegalStateException("读取待对账账单失败", e);
        }
    }

    @Override public List<BffBill> list(String accountId, int limit) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT * FROM bff_bill WHERE account_id=? ORDER BY created_at DESC LIMIT ?")) {
            ps.setString(1, accountId);
            ps.setInt(2, Math.max(1, limit <= 0 ? 50 : limit));
            return collect(ps);
        } catch (SQLException e) {
            throw new IllegalStateException("读取账单列表失败", e);
        }
    }

    @Override public List<BffBill> timeoutDue(Instant cutoff, int limit) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT * FROM bff_bill WHERE status='PENDING' AND created_at<=? " +
                     "ORDER BY created_at LIMIT ?")) {
            ps.setTimestamp(1, Timestamp.from(cutoff));
            ps.setInt(2, Math.max(1, limit));
            return collect(ps);
        } catch (SQLException e) {
            throw new IllegalStateException("读取超时账单失败", e);
        }
    }

    @Override public void markTimedOut(String id, String error) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_bill SET status='TIMEOUT',timed_out_at=now()," +
                     "alert_status='PENDING',alert_attempts=0,alert_error=?, " +
                     "alert_next_attempt_at=now(),last_error=? " +
                     "WHERE id=? AND status='PENDING'")) {
            ps.setString(1, error == null ? "" : error);
            ps.setString(2, error == null ? "" : error);
            ps.setString(3, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("标记账单超时失败", e);
        }
    }

    @Override public List<AlertDue> alertDue(Instant now, int limit) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT * FROM bff_bill WHERE status='TIMEOUT' " +
                     "AND alert_status IN ('PENDING','FAILED') " +
                     "AND (alert_next_attempt_at IS NULL OR alert_next_attempt_at<=?) " +
                     "ORDER BY alert_next_attempt_at LIMIT ?")) {
            ps.setTimestamp(1, Timestamp.from(now));
            ps.setInt(2, Math.max(1, limit));
            var out = new ArrayList<AlertDue>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new AlertDue(map(rs), rs.getInt("alert_attempts")));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("读取待投递告警失败", e);
        }
    }

    @Override public boolean claimAlert(String id) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_bill SET alert_status='SENDING', alert_attempts=alert_attempts+1 " +
                     "WHERE id=? AND status='TIMEOUT' AND alert_status IN ('PENDING','FAILED')")) {
            ps.setString(1, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("认领账单告警失败", e);
        }
    }

    @Override public void markAlertSent(String id) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_bill SET alert_status='SENT',alert_error='',alert_sent_at=now()," +
                     "alert_next_attempt_at=NULL WHERE id=?")) {
            ps.setString(1, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("标记告警已发送失败", e);
        }
    }

    @Override public void markAlertFailed(String id, String error, Instant nextAttemptAt,
                                            int attempts) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_bill SET alert_status='FAILED',alert_attempts=?,alert_error=?," +
                     "alert_next_attempt_at=? WHERE id=?")) {
            ps.setInt(1, Math.max(1, attempts));
            ps.setString(2, error == null ? "" : error);
            ps.setTimestamp(3, Timestamp.from(nextAttemptAt));
            ps.setString(4, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("标记告警失败失败", e);
        }
    }

    @Override public void markAlertDisabled(String id, String detail) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_bill SET alert_status='DISABLED',alert_error=?," +
                     "alert_next_attempt_at=NULL WHERE id=?")) {
            ps.setString(1, detail == null ? "" : detail);
            ps.setString(2, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("标记告警不可用失败", e);
        }
    }

    private BffBill update(String id, String sql, Instant now) throws IOException {
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(now));
            ps.setString(2, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("更新账单失败", e);
        }
        return findById(id).orElseThrow(() -> new IOException("读取账单失败: " + id));
    }

    private List<BffBill> query(String sql, String arg) {
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, arg);
            return collect(ps);
        } catch (SQLException e) {
            throw new IllegalStateException("读取账单失败", e);
        }
    }

    private static List<BffBill> collect(PreparedStatement ps) throws SQLException {
        var out = new ArrayList<BffBill>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(map(rs));
        }
        return out;
    }

    private static Optional<BffBill> find(Connection c, String sessionId, String turnId)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
            "SELECT * FROM bff_bill WHERE session_id=? AND turn_id=?")) {
            ps.setString(1, sessionId);
            ps.setString(2, turnId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        }
    }

    private static BffBill map(ResultSet rs) throws SQLException {
        return new BffBill(rs.getString("id"), rs.getString("user_id"),
            rs.getString("account_id"), rs.getString("session_id"), rs.getString("turn_id"),
            rs.getBigDecimal("amount"), rs.getString("currency"),
            BffBill.Status.valueOf(rs.getString("status")),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("settled_at") == null ? null : rs.getTimestamp("settled_at").toInstant(),
            rs.getInt("attempts"),
            rs.getTimestamp("next_attempt_at") == null ? null
                : rs.getTimestamp("next_attempt_at").toInstant(),
            rs.getString("last_error"));
    }
}
