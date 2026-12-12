package com.jujin.agent.cloud.store.session;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.effects.ApprovalGrantStore;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

import java.util.List;

/** 会话审批授权的 Postgres 实现：多副本共享，同一会话在任何副本都看到相同授权。 */
public final class PostgresApprovalGrantStore implements ApprovalGrantStore {

    private final Database db;

    public PostgresApprovalGrantStore(CloudDatabase database) {
        this.db = database.db();
    }

    @Override
    public void grant(SessionKey key, String toolName) {
        grant(key, toolName, 24 * 60 * 60 * 1000L);
    }

    @Override
    public void grant(SessionKey key, String toolName, long ttlMs) {
        if (key == null || toolName == null || toolName.isBlank()) return;
        long now = System.currentTimeMillis();
        long expires = expiresAt(now, ttlMs);
        String sql = "INSERT INTO cloud_approval_grant(account_id, session_id, tool, created_at, expires_at) "
            + "VALUES (?, ?, ?, ?, ?)";
        if ("postgresql".equals(db.dialect().dialectId())) {
            db.execute(sql + " ON CONFLICT (account_id, session_id, tool) "
                    + "DO UPDATE SET expires_at = EXCLUDED.expires_at",
                key.accountId(), key.sessionId(), toolName, now, expires);
        } else {
            // Portable fallback for non-Postgres test/embedded dialects: update first, then
            // insert. If another writer wins the insert race, retry the update; never swallow
            // connection/schema/constraint failures as though the grant already existed.
            int updated = db.execute("UPDATE cloud_approval_grant SET expires_at = ? "
                    + "WHERE account_id = ? AND session_id = ? AND tool = ?",
                expires, key.accountId(), key.sessionId(), toolName).rows();
            if (updated == 0) {
                try {
                    db.execute(sql, key.accountId(), key.sessionId(), toolName, now, expires);
                } catch (RuntimeException insertFailure) {
                    int retried = db.execute("UPDATE cloud_approval_grant SET expires_at = ? "
                            + "WHERE account_id = ? AND session_id = ? AND tool = ?",
                        expires, key.accountId(), key.sessionId(), toolName).rows();
                    if (retried == 0) throw insertFailure;
                }
            }
        }
    }


    static long expiresAt(long now, long ttlMs) {
        if (ttlMs <= 0) return now;
        return ttlMs > Long.MAX_VALUE - now ? Long.MAX_VALUE : now + ttlMs;
    }

    @Override
    public void revoke(SessionKey key, String toolName) {
        if (key == null || toolName == null) return;
        db.execute("DELETE FROM cloud_approval_grant WHERE account_id = ? AND session_id = ? AND tool = ?",
            key.accountId(), key.sessionId(), toolName);
    }

    @Override
    public boolean isGranted(SessionKey key, String toolName) {
        if (key == null || toolName == null) return false;
        return db.query("SELECT COUNT(*) AS n FROM cloud_approval_grant "
                + "WHERE account_id = ? AND session_id = ? AND tool = ? AND expires_at > ?",
                key.accountId(), key.sessionId(), toolName, System.currentTimeMillis())
            .one(Long.class).orElse(0L) > 0;
    }

    @Override
    public List<String> granted(SessionKey key) {
        if (key == null) return List.of();
        return db.query("SELECT tool FROM cloud_approval_grant WHERE account_id = ? AND session_id = ? "
                + "AND expires_at > ? ORDER BY tool",
                key.accountId(), key.sessionId(), System.currentTimeMillis())
            .list(Row.class).stream().map(r -> r.asString("tool")).toList();
    }

    @Override
    public void clear(SessionKey key) {
        if (key != null) {
            db.execute("DELETE FROM cloud_approval_grant WHERE account_id = ? AND session_id = ?",
                key.accountId(), key.sessionId());
        }
    }

    @Override
    public void purgeExpired(long now) {
        db.execute("DELETE FROM cloud_approval_grant WHERE expires_at <= ?", now);
    }

    @Override
    public int sessionCount() {
        purgeExpired(System.currentTimeMillis());
        return db.query("SELECT COUNT(*) AS n FROM (SELECT DISTINCT account_id, session_id "
                + "FROM cloud_approval_grant) x").one(Long.class).orElse(0L).intValue();
    }
}
