package com.jujin.agent.cloud.store.session;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.harness.loop.TurnLeaseStore;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

/** 一轮对话运行态的 Postgres 实现：会话闸、取消、卡住通知都跨副本可见。 */
public final class PostgresTurnLeaseStore implements TurnLeaseStore {

    private static final long LEASE_MS = 60_000;
    private final Database db;

    public PostgresTurnLeaseStore(CloudDatabase database) {
        this.db = database.db();
    }

    @Override
    public boolean tryStart(SessionKey key, long generation) {
        if (key == null) return false;
        long now = System.currentTimeMillis();
        long expires = now + LEASE_MS;
        if ("postgresql".equals(db.dialect().dialectId())) {
            return db.query("INSERT INTO cloud_turn_lease(account_id, session_id, generation, "
                    + "expires_at, cancel_requested, stall_notified, updated_at) "
                    + "VALUES (?, ?, ?, ?, 0, 0, ?) "
                    + "ON CONFLICT (account_id, session_id) DO UPDATE SET "
                    + "generation = EXCLUDED.generation, expires_at = EXCLUDED.expires_at, "
                    + "cancel_requested = 0, stall_notified = 0, "
                    + "updated_at = EXCLUDED.updated_at "
                    + "WHERE cloud_turn_lease.expires_at <= ? RETURNING generation",
                key.accountId(), key.sessionId(), generation, expires, now, now)
                .one(Long.class).isPresent();
        }
        synchronized (this) {
            var row = row(key);
            if (row != null && row.asLong("expires_at") > now) return false;
            if (row == null) {
                db.execute("INSERT INTO cloud_turn_lease(account_id, session_id, generation, "
                        + "expires_at, cancel_requested, stall_notified, updated_at) "
                        + "VALUES (?, ?, ?, ?, 0, 0, ?)",
                    key.accountId(), key.sessionId(), generation, expires, now);
            } else {
                db.execute("UPDATE cloud_turn_lease SET generation = ?, expires_at = ?, "
                        + "cancel_requested = 0, stall_notified = 0, updated_at = ? "
                        + "WHERE account_id = ? AND session_id = ?",
                    generation, expires, now, key.accountId(), key.sessionId());
            }
            return true;
        }
    }

    @Override
    public void heartbeat(SessionKey key, long generation) {
        if (key == null) return;
        db.execute("UPDATE cloud_turn_lease SET expires_at = ?, updated_at = ? "
                + "WHERE account_id = ? AND session_id = ? AND generation = ?",
            System.currentTimeMillis() + LEASE_MS, System.currentTimeMillis(),
            key.accountId(), key.sessionId(), generation);
    }

    @Override
    public void finish(SessionKey key, long generation) {
        if (key == null) return;
        db.execute("DELETE FROM cloud_turn_lease WHERE account_id = ? AND session_id = ? "
            + "AND generation = ?", key.accountId(), key.sessionId(), generation);
    }

    @Override
    public boolean isOwner(SessionKey key, long generation) {
        if (key == null) return false;
        return db.query("SELECT COUNT(*) AS n FROM cloud_turn_lease WHERE account_id = ? "
                + "AND session_id = ? AND generation = ? AND expires_at > ?",
            key.accountId(), key.sessionId(), generation, System.currentTimeMillis())
            .one(Long.class).orElse(0L) > 0;
    }

    @Override
    public boolean isRunning(SessionKey key) {
        if (key == null) return false;
        return db.query("SELECT COUNT(*) AS n FROM cloud_turn_lease WHERE account_id = ? "
                + "AND session_id = ? AND expires_at > ?", key.accountId(), key.sessionId(),
                System.currentTimeMillis()).one(Long.class).orElse(0L) > 0;
    }

    @Override
    public boolean cancel(SessionKey key) {
        if (key == null) return false;
        ensureRow(key);
        return db.execute("UPDATE cloud_turn_lease SET cancel_requested = 1, updated_at = ? "
                + "WHERE account_id = ? AND session_id = ? AND cancel_requested = 0",
            System.currentTimeMillis(), key.accountId(), key.sessionId()).rows() > 0;
    }

    @Override
    public boolean isCancelled(SessionKey key) {
        if (key == null) return false;
        return db.query("SELECT cancel_requested FROM cloud_turn_lease WHERE account_id = ? "
                + "AND session_id = ?", key.accountId(), key.sessionId())
            .one(Integer.class).orElse(0) == 1;
    }

    @Override
    public void clearCancel(SessionKey key) {
        if (key != null) {
            db.execute("UPDATE cloud_turn_lease SET cancel_requested = 0 "
                    + "WHERE account_id = ? AND session_id = ?", key.accountId(), key.sessionId());
        }
    }

    @Override
    public void clearCancel(SessionKey key, long generation) {
        if (key == null) return;
        db.execute("UPDATE cloud_turn_lease SET cancel_requested = 0 "
                + "WHERE account_id = ? AND session_id = ? AND generation = ?",
            key.accountId(), key.sessionId(), generation);
    }

    @Override
    public boolean markStall(SessionKey key) {
        if (key == null) return false;
        ensureRow(key);
        return db.execute("UPDATE cloud_turn_lease SET stall_notified = 1, updated_at = ? "
                + "WHERE account_id = ? AND session_id = ? AND stall_notified = 0",
            System.currentTimeMillis(), key.accountId(), key.sessionId()).rows() > 0;
    }

    @Override
    public boolean markStall(SessionKey key, long generation) {
        if (key == null) return false;
        return db.execute("UPDATE cloud_turn_lease SET stall_notified = 1, updated_at = ? "
                + "WHERE account_id = ? AND session_id = ? AND generation = ? "
                + "AND stall_notified = 0",
            System.currentTimeMillis(), key.accountId(), key.sessionId(), generation)
            .rows() > 0;
    }

    @Override
    public void clearStall(SessionKey key) {
        if (key != null) {
            db.execute("UPDATE cloud_turn_lease SET stall_notified = 0 "
                    + "WHERE account_id = ? AND session_id = ?", key.accountId(), key.sessionId());
        }
    }

    @Override
    public void clearStall(SessionKey key, long generation) {
        if (key == null) return;
        db.execute("UPDATE cloud_turn_lease SET stall_notified = 0 "
                + "WHERE account_id = ? AND session_id = ? AND generation = ?",
            key.accountId(), key.sessionId(), generation);
    }

    @Override
    public int cancellingCount() {
        return db.query("SELECT COUNT(*) AS n FROM cloud_turn_lease WHERE cancel_requested = 1")
            .one(Long.class).orElse(0L).intValue();
    }

    private Row row(SessionKey key) {
        return db.query("SELECT * FROM cloud_turn_lease WHERE account_id = ? AND session_id = ?",
            key.accountId(), key.sessionId()).one(Row.class).orElse(null);
    }

    private void ensureRow(SessionKey key) {
        if (row(key) != null) return;
        String sql = "INSERT INTO cloud_turn_lease(account_id, session_id, generation, expires_at, "
            + "cancel_requested, stall_notified, updated_at) VALUES (?, ?, 0, 0, 0, 0, ?)";
        if ("postgresql".equals(db.dialect().dialectId())) {
            db.execute(sql + " ON CONFLICT (account_id, session_id) DO NOTHING",
                key.accountId(), key.sessionId(), System.currentTimeMillis());
        } else {
            try {
                db.execute(sql, key.accountId(), key.sessionId(), System.currentTimeMillis());
            } catch (RuntimeException ignored) {
                // 已存在
            }
        }
    }
}
