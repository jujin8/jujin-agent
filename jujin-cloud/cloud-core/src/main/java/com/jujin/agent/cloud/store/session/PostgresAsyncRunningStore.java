package com.jujin.agent.cloud.store.session;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.harness.loop.AsyncRunningStore;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

/** AsyncTurns 的跨副本运行登记；10 分钟过期，避免崩溃后永久占用。 */
public final class PostgresAsyncRunningStore implements AsyncRunningStore {

    private static final long TTL_MS = 10 * 60 * 1000;
    private final Database db;

    public PostgresAsyncRunningStore(CloudDatabase database) {
        this.db = database.db();
    }

    @Override
    public boolean add(SessionKey key) {
        if (key == null) return false;
        long now = System.currentTimeMillis();
        long expires = now + TTL_MS;
        if ("postgresql".equals(db.dialect().dialectId())) {
            return db.query("INSERT INTO cloud_async_running(account_id, session_id, expires_at) "
                    + "VALUES (?, ?, ?) ON CONFLICT (account_id, session_id) DO UPDATE "
                    + "SET expires_at = EXCLUDED.expires_at WHERE cloud_async_running.expires_at <= ? "
                    + "RETURNING account_id", key.accountId(), key.sessionId(), expires, now)
                .one(String.class).isPresent();
        }
        synchronized (this) {
            var row = row(key);
            if (row != null && row.asLong("expires_at") > now) return false;
            if (row == null) {
                db.execute("INSERT INTO cloud_async_running(account_id, session_id, expires_at) "
                    + "VALUES (?, ?, ?)", key.accountId(), key.sessionId(), expires);
            } else {
                db.execute("UPDATE cloud_async_running SET expires_at = ? "
                        + "WHERE account_id = ? AND session_id = ?", expires,
                    key.accountId(), key.sessionId());
            }
            return true;
        }
    }

    @Override
    public void remove(SessionKey key) {
        if (key != null) {
            db.execute("DELETE FROM cloud_async_running WHERE account_id = ? AND session_id = ?",
                key.accountId(), key.sessionId());
        }
    }

    @Override
    public boolean contains(SessionKey key) {
        if (key == null) return false;
        return db.query("SELECT COUNT(*) AS n FROM cloud_async_running WHERE account_id = ? "
                + "AND session_id = ? AND expires_at > ?", key.accountId(), key.sessionId(),
                System.currentTimeMillis()).one(Long.class).orElse(0L) > 0;
    }

    @Override
    public boolean touch(SessionKey key) {
        if (key == null) return false;
        long now = System.currentTimeMillis();
        return db.execute("UPDATE cloud_async_running SET expires_at = ? "
                + "WHERE account_id = ? AND session_id = ? AND expires_at > ?",
            now + TTL_MS, key.accountId(), key.sessionId(), now).rows() > 0;
    }

    @Override
    public int count() {
        return db.query("SELECT COUNT(*) AS n FROM cloud_async_running WHERE expires_at > ?",
            System.currentTimeMillis()).one(Long.class).orElse(0L).intValue();
    }

    private Row row(SessionKey key) {
        return db.query("SELECT expires_at FROM cloud_async_running "
                + "WHERE account_id = ? AND session_id = ?", key.accountId(), key.sessionId())
            .one(Row.class).orElse(null);
    }
}
