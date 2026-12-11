package com.jujin.bff.storage.postgres;

import com.jujin.bff.model.BffTopup;
import com.jujin.bff.port.BffTopupStorePort;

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

/** PostgreSQL 充值订单：account_id+idempotency_key 唯一。 */
public final class BffPostgresTopupStore implements BffTopupStorePort {

    private final BffPostgres db;

    public BffPostgresTopupStore(BffPostgres db) { this.db = db; }

    @Override public BffTopup create(String accountId, BigDecimal amount, String currency,
                                     String idempotencyKey, String provider, String channel)
            throws IOException {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "INSERT INTO bff_topup(id,account_id,amount,currency,status,idempotency_key," +
                     "provider,channel,created_at) VALUES (?,?,?,?, 'PENDING',?,?,?,?) " +
                     "ON CONFLICT (account_id,idempotency_key) DO NOTHING")) {
            ps.setString(1, "topup_" + UUID.randomUUID());
            ps.setString(2, accountId);
            ps.setBigDecimal(3, amount);
            ps.setString(4, currency == null ? "CNY" : currency);
            ps.setString(5, idempotencyKey);
            ps.setString(6, provider == null || provider.isBlank() ? "generic" : provider);
            ps.setString(7, channel);
            ps.setTimestamp(8, Timestamp.from(Instant.now()));
            ps.executeUpdate();
            try (PreparedStatement select = c.prepareStatement(
                "SELECT * FROM bff_topup WHERE account_id=? AND idempotency_key=?")) {
                select.setString(1, accountId);
                select.setString(2, idempotencyKey);
                try (ResultSet rs = select.executeQuery()) {
                    if (!rs.next()) throw new IOException("创建充值订单后读不到记录");
                    return map(rs);
                }
            }
        } catch (SQLException e) {
            throw new IOException("创建充值订单失败", e);
        }
    }

    @Override public Optional<BffTopup> find(String id) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement("SELECT * FROM bff_topup WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取充值订单失败", e);
        }
    }

    @Override public BffTopup attachPayUrl(String id, String payUrl) throws IOException {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET pay_url=? WHERE id=?")) {
            ps.setString(1, payUrl);
            ps.setString(2, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("更新充值支付链接失败", e);
        }
        return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
    }

    @Override public BffTopup markPaid(String id, String providerRef) throws IOException {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET status='PAID',provider_ref=?,paid_at=? " +
                     "WHERE id=? AND status='PENDING'")) {
            ps.setString(1, providerRef);
            ps.setTimestamp(2, Timestamp.from(Instant.now()));
            ps.setString(3, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("更新充值订单失败", e);
        }
        return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
    }

    @Override public BffTopup markFailed(String id) throws IOException {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET status='FAILED' WHERE id=? AND status='PENDING'")) {
            ps.setString(1, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("更新充值订单失败", e);
        }
        return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
    }

    @Override public BffTopup beginRefund(String id, String refundRef) throws IOException {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET status='REFUNDING',refund_ref=?,refunded_at=NULL," +
                     "refund_attempts=0,refund_next_attempt_at=now() " +
                     "WHERE id=? AND status='PAID'")) {
            ps.setString(1, refundRef);
            ps.setString(2, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("开始充值退款失败", e);
        }
        return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
    }

    @Override public BffTopup finishRefund(String id) throws IOException {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET status='REFUNDED',refunded_at=?," +
                     "refund_next_attempt_at=NULL WHERE id=? AND status='REFUNDING'")) {
            ps.setTimestamp(1, Timestamp.from(Instant.now()));
            ps.setString(2, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("完成充值退款失败", e);
        }
        return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
    }

    @Override public BffTopup resetRefund(String id) throws IOException {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET status='PAID',refund_ref=NULL,refunded_at=NULL," +
                     "refund_next_attempt_at=NULL WHERE id=? AND status='REFUNDING'")) {
            ps.setString(1, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("回退充值退款状态失败", e);
        }
        return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
    }

    @Override public Optional<BffTopup> findByRefundRef(String refundRef) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT * FROM bff_topup WHERE refund_ref=?")) {
            ps.setString(1, refundRef);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("按退款号读取充值订单失败", e);
        }
    }

    @Override public List<RefundDue> refundsDue(Instant now, int limit) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT * FROM bff_topup WHERE status='REFUNDING' " +
                     "AND (refund_next_attempt_at IS NULL OR refund_next_attempt_at<=?) " +
                     "ORDER BY refund_next_attempt_at LIMIT ?")) {
            ps.setTimestamp(1, Timestamp.from(now));
            ps.setInt(2, Math.max(1, limit));
            var out = new ArrayList<RefundDue>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new RefundDue(map(rs), rs.getInt("refund_attempts")));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("读取待回查退款失败", e);
        }
    }

    @Override public void markRefundChecked(String id, Instant nextAttemptAt, int attempts) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET refund_attempts=?,refund_next_attempt_at=? " +
                     "WHERE id=? AND status='REFUNDING'")) {
            ps.setInt(1, Math.max(1, attempts));
            ps.setTimestamp(2, Timestamp.from(nextAttemptAt));
            ps.setString(3, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("更新退款回查时间失败", e);
        }
    }

    @Override public List<BffTopup> list(String accountId, int limit) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT * FROM bff_topup WHERE account_id=? ORDER BY created_at DESC LIMIT ?")) {
            ps.setString(1, accountId);
            ps.setInt(2, Math.max(1, limit <= 0 ? 20 : limit));
            var out = new ArrayList<BffTopup>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(map(rs));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("读取充值订单失败", e);
        }
    }

    private static BffTopup map(ResultSet rs) throws SQLException {
        return new BffTopup(rs.getString("id"), rs.getString("account_id"),
            rs.getString("provider"), rs.getString("channel"),
            rs.getBigDecimal("amount"), rs.getString("currency"),
            BffTopup.Status.valueOf(rs.getString("status")),
            rs.getString("idempotency_key"), rs.getString("provider_ref"), rs.getString("pay_url"),
            rs.getString("refund_ref"),
            rs.getTimestamp("refunded_at") == null ? null : rs.getTimestamp("refunded_at").toInstant(),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("paid_at") == null ? null : rs.getTimestamp("paid_at").toInstant());
    }
}
