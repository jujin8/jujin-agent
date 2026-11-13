package com.jujin.agent.cloud.store;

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
        if (key == null || toolName == null || toolName.isBlank()) return;
        String sql = "INSERT INTO cloud_approval_grant(account_id, session_id, tool, created_at) "
            + "VALUES (?, ?, ?, ?)";
        if ("postgresql".equals(db.dialect().dialectId())) {
            db.execute(sql + " ON CONFLICT (account_id, session_id, tool) DO NOTHING",
                key.accountId(), key.sessionId(), toolName, System.currentTimeMillis());
        } else {
            try {
                db.execute(sql, key.accountId(), key.sessionId(), toolName, System.currentTimeMillis());
            } catch (RuntimeException ignored) {
                // 已存在，幂等
            }
        }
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
                + "WHERE account_id = ? AND session_id = ? AND tool = ?",
                key.accountId(), key.sessionId(), toolName).one(Long.class).orElse(0L) > 0;
    }

    @Override
    public List<String> granted(SessionKey key) {
        if (key == null) return List.of();
        return db.query("SELECT tool FROM cloud_approval_grant WHERE account_id = ? AND session_id = ? "
                + "ORDER BY tool", key.accountId(), key.sessionId())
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
    public int sessionCount() {
        return db.query("SELECT COUNT(*) AS n FROM (SELECT DISTINCT account_id, session_id "
                + "FROM cloud_approval_grant) x").one(Long.class).orElse(0L).intValue();
    }
}
