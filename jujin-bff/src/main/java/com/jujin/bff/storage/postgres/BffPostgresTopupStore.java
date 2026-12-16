package com.jujin.bff.storage.postgres;

import com.jujin.bff.model.BffTopup;
import com.jujin.bff.model.BffInsufficientFundsException;
import com.jujin.bff.port.BffAtomicRefundStore;
import com.jujin.bff.port.BffAtomicTopupStore;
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
public final class BffPostgresTopupStore implements BffTopupStorePort, BffAtomicRefundStore,
    BffAtomicTopupStore {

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
            // 微信支付 out_trade_no 限 32 字符：使用 tp_ + 29 位 hex（总长 32），
            // 不能把带连字符的 "topup_"+UUID（42 字符）直接传给渠道。
            ps.setString(1, "tp_" + UUID.randomUUID().toString()
                .replace("-", "").substring(0, 29));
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

    @Override public boolean claimPayLink(String id) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET pay_url='' WHERE id=? AND status='PENDING' " +
                     "AND (pay_url IS NULL OR pay_url='')")) {
            ps.setString(1, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("认领支付链接生成失败", e);
        }
    }

    @Override public void releasePayLink(String id) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET pay_url=NULL WHERE id=? AND pay_url=''")) {
            ps.setString(1, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("释放支付链接占位失败", e);
        }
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

    @Override
    public BffTopup markPaidAndCredit(String id, String providerRef, BigDecimal expectedAmount)
            throws IOException {
        try (Connection c = db.open()) {
            c.setAutoCommit(false);
            try {
                String accountId;
                BigDecimal amount;
                String status;
                try (PreparedStatement ps = c.prepareStatement(
                    "SELECT account_id,amount,status FROM bff_topup WHERE id=? FOR UPDATE")) {
                    ps.setString(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            c.rollback();
                            throw new IOException("充值订单不存在: " + id);
                        }
                        accountId = rs.getString("account_id");
                        amount = rs.getBigDecimal("amount");
                        status = rs.getString("status");
                    }
                }
                if (expectedAmount != null && amount.compareTo(expectedAmount) != 0) {
                    c.rollback();
                    throw new IOException("充值订单金额不一致");
                }
                if (!"PENDING".equals(status)) {
                    // 已 PAID/FAILED/其他终态：幂等返回，绝不再改钱包。
                    c.commit();
                    return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
                }
                ensureWallet(c, accountId);
                BigDecimal balance;
                try (PreparedStatement ps = c.prepareStatement(
                    "SELECT balance FROM bff_wallet WHERE account_id=? FOR UPDATE")) {
                    ps.setString(1, accountId);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        balance = rs.getBigDecimal(1);
                    }
                }
                String creditRef = "topup:" + id;
                if (!walletTxExists(c, accountId, creditRef)) {
                    Instant now = Instant.now();
                    BigDecimal next = balance.add(amount);
                    updateWallet(c, accountId, next, now);
                    insertWalletTx(c, accountId, "CREDIT", amount, next, creditRef, now);
                }
                try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE bff_topup SET status='PAID',provider_ref=?,paid_at=? "
                        + "WHERE id=? AND status='PENDING'")) {
                    ps.setString(1, providerRef == null ? "" : providerRef);
                    ps.setTimestamp(2, Timestamp.from(Instant.now()));
                    ps.setString(3, id);
                    if (ps.executeUpdate() != 1) {
                        c.rollback();
                        return find(id).orElseThrow(() ->
                            new IOException("读取充值订单失败: " + id));
                    }
                }
                c.commit();
                return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("原子充值入账失败", e);
        }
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

    @Override public BffTopup beginRefund(String id, String refundRef, String reason)
            throws IOException {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET status='REFUNDING',refund_ref=?,refund_reason=?," +
                     "refunded_at=NULL,refund_attempts=0,refund_reissue_attempts=0," +
                     "refund_next_attempt_at=now() WHERE id=? AND status='PAID'")) {
            ps.setString(1, refundRef);
            ps.setString(2, reason == null ? "" : reason);
            ps.setString(3, id);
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

    @Override public BffTopup finishRefund(String id, String refundRef) throws IOException {
        if (refundRef == null || refundRef.isBlank()) return finishRefund(id);
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET status='REFUNDED',refunded_at=?," +
                     "refund_next_attempt_at=NULL WHERE id=? AND status='REFUNDING' " +
                     "AND refund_ref=?")) {
            ps.setTimestamp(1, Timestamp.from(Instant.now()));
            ps.setString(2, id);
            ps.setString(3, refundRef);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("完成充值退款失败", e);
        }
        return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
    }

    @Override public BffTopup resetRefund(String id) throws IOException {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET status='PAID',refunded_at=NULL," +
                     "refund_next_attempt_at=NULL WHERE id=? AND status='REFUNDING'")) {
            ps.setString(1, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("回退充值退款状态失败", e);
        }
        return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
    }

    @Override public BffTopup resetRefund(String id, String refundRef) throws IOException {
        if (refundRef == null || refundRef.isBlank()) return resetRefund(id);
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET status='PAID',refunded_at=NULL," +
                     "refund_next_attempt_at=NULL WHERE id=? AND status='REFUNDING' " +
                     "AND refund_ref=?")) {
            ps.setString(1, id);
            ps.setString(2, refundRef);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("回退充值退款状态失败", e);
        }
        return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
    }

    @Override
    public BffTopup beginRefundAndDebit(String id, String refundRef, String reason)
            throws IOException {
        try (Connection c = db.open()) {
            c.setAutoCommit(false);
            try {
                String accountId;
                BigDecimal amount;
                String status;
                try (PreparedStatement ps = c.prepareStatement(
                    "SELECT account_id,amount,status FROM bff_topup WHERE id=? FOR UPDATE")) {
                    ps.setString(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            c.rollback();
                            throw new IOException("充值订单不存在: " + id);
                        }
                        accountId = rs.getString("account_id");
                        amount = rs.getBigDecimal("amount");
                        status = rs.getString("status");
                    }
                }
                if ("REFUNDED".equals(status) || "REFUNDING".equals(status)
                        || !"PAID".equals(status)) {
                    // 幂等/不可退：不改钱包；由服务层按返回状态决定 409 或直接返回。
                    c.commit();
                    return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
                }
                ensureWallet(c, accountId);
                BigDecimal balance;
                try (PreparedStatement ps = c.prepareStatement(
                    "SELECT balance FROM bff_wallet WHERE account_id=? FOR UPDATE")) {
                    ps.setString(1, accountId);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        balance = rs.getBigDecimal(1);
                    }
                }
                String debitRef = "refund-topup:" + id + ":" + refundRef;
                if (!walletTxExists(c, accountId, debitRef)) {
                    BigDecimal next = balance.subtract(amount);
                    if (next.signum() < 0) {
                        c.rollback();
                        throw new BffInsufficientFundsException(balance);
                    }
                    Instant now = Instant.now();
                    updateWallet(c, accountId, next, now);
                    insertWalletTx(c, accountId, "DEBIT", amount, next, debitRef, now);
                }
                try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE bff_topup SET status='REFUNDING',refund_ref=?,refund_reason=?," +
                        "refunded_at=NULL,refund_attempts=0,refund_reissue_attempts=0," +
                        "refund_next_attempt_at=now() WHERE id=? AND status='PAID'")) {
                    ps.setString(1, refundRef);
                    ps.setString(2, reason == null ? "" : reason);
                    ps.setString(3, id);
                    if (ps.executeUpdate() != 1) {
                        c.rollback();
                        return find(id).orElseThrow(() ->
                            new IOException("读取充值订单失败: " + id));
                    }
                }
                c.commit();
                return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("原子开始退款失败", e);
        }
    }

    @Override
    public BffTopup revertRefundAndCredit(String id) throws IOException {
        return revertRefundAndCredit(id, null);
    }

    @Override
    public BffTopup revertRefundAndCredit(String id, String expectedRefundRef) throws IOException {
        try (Connection c = db.open()) {
            c.setAutoCommit(false);
            try {
                String accountId;
                BigDecimal amount;
                String status;
                String refundRef;
                try (PreparedStatement ps = c.prepareStatement(
                    "SELECT account_id,amount,status,refund_ref FROM bff_topup " +
                        "WHERE id=? FOR UPDATE")) {
                    ps.setString(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            c.rollback();
                            throw new IOException("充值订单不存在: " + id);
                        }
                        accountId = rs.getString("account_id");
                        amount = rs.getBigDecimal("amount");
                        status = rs.getString("status");
                        refundRef = rs.getString("refund_ref");
                    }
                }
                if (!"REFUNDING".equals(status)
                        || (expectedRefundRef != null && !expectedRefundRef.isBlank()
                            && !expectedRefundRef.equals(refundRef))) {
                    // 幂等/过期回调：状态不匹配或已换成新 refundRef，不改状态不加钱。
                    c.commit();
                    return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
                }
                ensureWallet(c, accountId);
                BigDecimal balance;
                try (PreparedStatement ps = c.prepareStatement(
                    "SELECT balance FROM bff_wallet WHERE account_id=? FOR UPDATE")) {
                    ps.setString(1, accountId);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        balance = rs.getBigDecimal(1);
                    }
                }
                String creditRef = "refund-revert:"
                    + (refundRef == null || refundRef.isBlank() ? "topup:" + id : refundRef);
                // 只有确实扣过款才加回：旧实现的崩溃行可能“REFUNDING 但没扣”，
                // 无脑 credit 等于凭空造钱。
                if (refundDebitExists(c, accountId, id, refundRef)
                        && !walletTxExists(c, accountId, creditRef)) {
                    Instant now = Instant.now();
                    BigDecimal next = balance.add(amount);
                    updateWallet(c, accountId, next, now);
                    insertWalletTx(c, accountId, "CREDIT", amount, next, creditRef, now);
                }
                try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE bff_topup SET status='PAID',refunded_at=NULL," +
                        "refund_next_attempt_at=NULL WHERE id=? AND status='REFUNDING'")) {
                    ps.setString(1, id);
                    ps.executeUpdate();
                }
                c.commit();
                return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("原子回退退款失败", e);
        }
    }

    private static void ensureWallet(Connection c, String accountId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
            "INSERT INTO bff_wallet(account_id,currency,balance,updated_at) " +
                "VALUES (?,'CNY',0,?) ON CONFLICT (account_id) DO NOTHING")) {
            ps.setString(1, accountId);
            ps.setTimestamp(2, Timestamp.from(Instant.now()));
            ps.executeUpdate();
        }
    }

    @Override
    public BffTopup reconcileGenericRefund(String id) throws IOException {
        return reconcileGenericRefund(id, null);
    }

    @Override
    public BffTopup reconcileGenericRefund(String id, String expectedRefundRef) throws IOException {
        try (Connection c = db.open()) {
            c.setAutoCommit(false);
            try {
                String accountId;
                String status;
                String refundRef;
                try (PreparedStatement ps = c.prepareStatement(
                    "SELECT account_id,status,refund_ref FROM bff_topup " +
                        "WHERE id=? FOR UPDATE")) {
                    ps.setString(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            c.rollback();
                            throw new IOException("充值订单不存在: " + id);
                        }
                        accountId = rs.getString("account_id");
                        status = rs.getString("status");
                        refundRef = rs.getString("refund_ref");
                    }
                }
                if (!"REFUNDING".equals(status)
                        || (expectedRefundRef != null && !expectedRefundRef.isBlank()
                            && !expectedRefundRef.equals(refundRef))) {
                    c.commit();
                    return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
                }
                if (refundDebitExists(c, accountId, id, refundRef)) {
                    try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE bff_topup SET status='REFUNDED',refunded_at=?," +
                            "refund_next_attempt_at=NULL WHERE id=? AND status='REFUNDING'")) {
                        ps.setTimestamp(1, Timestamp.from(Instant.now()));
                        ps.setString(2, id);
                        ps.executeUpdate();
                    }
                } else {
                    // 存量崩溃行：没扣过款，只能回 PAID，不能算退过。
                    try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE bff_topup SET status='PAID',refunded_at=NULL," +
                            "refund_next_attempt_at=NULL WHERE id=? AND status='REFUNDING'")) {
                        ps.setString(1, id);
                        ps.executeUpdate();
                    }
                }
                c.commit();
                return find(id).orElseThrow(() -> new IOException("读取充值订单失败: " + id));
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("generic 退款收尾失败", e);
        }
    }

    private static boolean refundDebitExists(Connection c, String accountId, String topupId,
                                             String refundRef) throws SQLException {
        if (refundRef != null && !refundRef.isBlank()) {
            return walletTxExists(c, accountId, "refund-topup:" + topupId + ":" + refundRef);
        }
        try (PreparedStatement ps = c.prepareStatement(
            "SELECT 1 FROM bff_wallet_tx WHERE account_id=? AND reference LIKE ?")) {
            ps.setString(1, accountId);
            ps.setString(2, "refund-topup:" + topupId + ":%");
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean walletTxExists(Connection c, String accountId, String reference)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
            "SELECT 1 FROM bff_wallet_tx WHERE account_id=? AND reference=?")) {
            ps.setString(1, accountId);
            ps.setString(2, reference);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void updateWallet(Connection c, String accountId, BigDecimal balance,
                                     Instant now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
            "UPDATE bff_wallet SET balance=?,updated_at=? WHERE account_id=?")) {
            ps.setBigDecimal(1, balance);
            ps.setTimestamp(2, Timestamp.from(now));
            ps.setString(3, accountId);
            ps.executeUpdate();
        }
    }

    private static void insertWalletTx(Connection c, String accountId, String type,
                                       BigDecimal amount, BigDecimal balanceAfter,
                                       String reference, Instant now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
            "INSERT INTO bff_wallet_tx(id,account_id,type,amount,currency,balance_after," +
                "reference,created_at) VALUES (?,?,?,?,?,?,?,?)")) {
            ps.setString(1, "wt_" + UUID.randomUUID());
            ps.setString(2, accountId);
            ps.setString(3, type);
            ps.setBigDecimal(4, amount);
            ps.setString(5, "CNY");
            ps.setBigDecimal(6, balanceAfter);
            ps.setString(7, reference);
            ps.setTimestamp(8, Timestamp.from(now));
            ps.executeUpdate();
        }
    }

    @Override public Optional<BffTopup> findByRefundRef(String refundRef) {
        if (refundRef == null || refundRef.isBlank()) return Optional.empty();
        try (Connection c = db.open()) {
            try (PreparedStatement ps = c.prepareStatement(
                 "SELECT * FROM bff_topup WHERE refund_ref=?")) {
                ps.setString(1, refundRef);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return Optional.of(map(rs));
                }
            }
            // 旧退款号被新退款覆盖后，bff_topup.refund_ref 只保留当前值；
            // 扣款流水 reference 仍保留历史 refundRef（refund-topup:<id>:<ref>），
            // 晚到的旧 FAILED 回调据此仍能定位订单并幂等忽略，而不是 404 让渠道无限重试。
            String suffix = ":" + refundRef;
            String topupId = null;
            try (PreparedStatement ps = c.prepareStatement(
                 "SELECT reference FROM bff_wallet_tx WHERE reference LIKE 'refund-topup:%' " +
                     "AND right(reference, ?) = ? LIMIT 1")) {
                ps.setInt(1, suffix.length());
                ps.setString(2, suffix);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String reference = rs.getString(1);
                        int start = "refund-topup:".length();
                        int end = reference.length() - suffix.length();
                        if (end > start) topupId = reference.substring(start, end);
                    }
                }
            }
            if (topupId == null) return Optional.empty();
            try (PreparedStatement ps = c.prepareStatement(
                 "SELECT * FROM bff_topup WHERE id=?")) {
                ps.setString(1, topupId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(map(rs)) : Optional.empty();
                }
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
                while (rs.next()) out.add(new RefundDue(map(rs),
                    rs.getInt("refund_attempts"), rs.getInt("refund_reissue_attempts")));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("读取待回查退款失败", e);
        }
    }

    @Override public void markRefundReissueAttempt(String id, int reissueAttempts) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET refund_reissue_attempts=? " +
                     "WHERE id=? AND status='REFUNDING'")) {
            ps.setInt(1, Math.max(0, reissueAttempts));
            ps.setString(2, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("更新退款重发次数失败", e);
        }
    }

    @Override public void markRefundChecked(String id, Instant nextAttemptAt, int attempts,
                                          int reissueAttempts) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "UPDATE bff_topup SET refund_attempts=?,refund_reissue_attempts=?," +
                     "refund_next_attempt_at=? WHERE id=? AND status='REFUNDING'")) {
            ps.setInt(1, Math.max(1, attempts));
            ps.setInt(2, Math.max(0, reissueAttempts));
            ps.setTimestamp(3, Timestamp.from(nextAttemptAt));
            ps.setString(4, id);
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
            rs.getTimestamp("paid_at") == null ? null : rs.getTimestamp("paid_at").toInstant(),
            rs.getString("refund_reason"),
            rs.getInt("refund_reissue_attempts"));
    }
}
