package com.jujin.bff.storage.postgres;

import com.jujin.bff.model.BffWallet;
import com.jujin.bff.model.BffWalletTransaction;
import com.jujin.bff.port.BffWalletStorePort;
import com.jujin.bff.model.BffInsufficientFundsException;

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
import java.util.UUID;

/** PostgreSQL 钱包：行锁 + 唯一 reference 保证多副本下扣款/流水幂等。 */
public final class BffPostgresWalletStore implements BffWalletStorePort {

    private final BffPostgres db;

    public BffPostgresWalletStore(BffPostgres db) { this.db = db; }

    @Override public BffWallet wallet(String accountId) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT currency,balance,updated_at FROM bff_wallet WHERE account_id=?")) {
            ps.setString(1, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new BffWallet(accountId, rs.getString("currency"),
                        rs.getBigDecimal("balance"), rs.getTimestamp("updated_at").toInstant());
                }
            }
            return new BffWallet(accountId, "CNY", BigDecimal.ZERO, Instant.now());
        } catch (SQLException e) {
            throw new IllegalStateException("读取钱包失败", e);
        }
    }

    @Override public BffWalletTransaction credit(String accountId, BigDecimal amount,
                                                  String reference) throws IOException {
        return apply(accountId, amount, reference, true);
    }

    @Override public BffWalletTransaction debit(String accountId, BigDecimal amount,
                                                 String reference) throws IOException {
        return apply(accountId, amount, reference, false);
    }

    @Override public List<BffWalletTransaction> transactions(String accountId, int limit) {
        int n = Math.max(1, limit <= 0 ? 50 : limit);
        var out = new ArrayList<BffWalletTransaction>();
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT id,account_id,type,amount,currency,balance_after,reference,created_at " +
                     "FROM bff_wallet_tx WHERE account_id=? ORDER BY created_at DESC LIMIT ?")) {
            ps.setString(1, accountId);
            ps.setInt(2, n);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(map(rs));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("读取钱包流水失败", e);
        }
    }

    private BffWalletTransaction apply(String accountId, BigDecimal amount, String reference,
                                       boolean credit) throws IOException {
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("金额必须大于 0");
        }
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("accountId 不能为空");
        }
        try (Connection c = db.open()) {
            c.setAutoCommit(false);
            try {
                ensureAccount(c, accountId);
                BigDecimal balance;
                try (PreparedStatement ps = c.prepareStatement(
                    "SELECT balance FROM bff_wallet WHERE account_id=? FOR UPDATE")) {
                    ps.setString(1, accountId);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        balance = rs.getBigDecimal(1);
                    }
                }
                // reference 检查必须在拿到行锁之后：否则两个副本会同时看到“没有这个
                // reference”，后一个在唯一索引上失败而不是幂等返回已有流水。
                if (reference != null && !reference.isBlank()) {
                    var existing = findReference(c, accountId, reference);
                    if (existing != null) {
                        c.rollback();
                        return existing;
                    }
                }
                BigDecimal next = credit ? balance.add(amount) : balance.subtract(amount);
                if (!credit && next.signum() < 0) {
                    c.rollback();
                    throw new BffInsufficientFundsException(balance);
                }
                Instant now = Instant.now();
                try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE bff_wallet SET balance=?,updated_at=? WHERE account_id=?")) {
                    ps.setBigDecimal(1, next);
                    ps.setTimestamp(2, Timestamp.from(now));
                    ps.setString(3, accountId);
                    ps.executeUpdate();
                }
                var tx = new BffWalletTransaction("wt_" + UUID.randomUUID(), accountId,
                    credit ? "CREDIT" : "DEBIT", amount, "CNY", next,
                    reference == null ? "" : reference, now);
                try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO bff_wallet_tx(id,account_id,type,amount,currency,balance_after," +
                        "reference,created_at) VALUES (?,?,?,?,?,?,?,?)")) {
                    ps.setString(1, tx.id());
                    ps.setString(2, tx.accountId());
                    ps.setString(3, tx.type());
                    ps.setBigDecimal(4, tx.amount());
                    ps.setString(5, tx.currency());
                    ps.setBigDecimal(6, tx.balanceAfter());
                    ps.setString(7, tx.reference().isBlank() ? null : tx.reference());
                    ps.setTimestamp(8, Timestamp.from(tx.createdAt()));
                    ps.executeUpdate();
                }
                c.commit();
                return tx;
            } catch (SQLException | BffInsufficientFundsException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("钱包扣款失败", e);
        }
    }

    private static void ensureAccount(Connection c, String accountId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
            "INSERT INTO bff_wallet(account_id,currency,balance,updated_at) " +
                "VALUES (?,'CNY',0,?) ON CONFLICT (account_id) DO NOTHING")) {
            ps.setString(1, accountId);
            ps.setTimestamp(2, Timestamp.from(Instant.now()));
            ps.executeUpdate();
        }
    }

    private static BffWalletTransaction findReference(Connection c, String accountId,
                                                       String reference) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
            "SELECT id,account_id,type,amount,currency,balance_after,reference,created_at " +
                "FROM bff_wallet_tx WHERE account_id=? AND reference=?")) {
            ps.setString(1, accountId);
            ps.setString(2, reference);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? map(rs) : null;
            }
        }
    }

    private static BffWalletTransaction map(ResultSet rs) throws SQLException {
        return new BffWalletTransaction(rs.getString("id"), rs.getString("account_id"),
            rs.getString("type"), rs.getBigDecimal("amount"), rs.getString("currency"),
            rs.getBigDecimal("balance_after"), rs.getString("reference"),
            rs.getTimestamp("created_at").toInstant());
    }
}
