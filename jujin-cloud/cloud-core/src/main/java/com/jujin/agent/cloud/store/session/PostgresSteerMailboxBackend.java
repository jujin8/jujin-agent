package com.jujin.agent.cloud.store.session;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.harness.loop.SteerMailbox;
import com.jujin.agent.harness.loop.SteerMailboxBackend;
import com.jujin.agent.runtime.core.SteerNote;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 跨副本插话邮箱：每条一行，顺序由共享 state 分配。 */
public final class PostgresSteerMailboxBackend implements SteerMailboxBackend {

    private final Database db;

    public PostgresSteerMailboxBackend(CloudDatabase database) {
        this.db = database.db();
    }

    private void ensureState(SessionKey key) {
        long n = db.query("SELECT COUNT(*) AS n FROM cloud_steer_state "
                + "WHERE account_id = ? AND session_id = ?",
            key.accountId(), key.sessionId()).one(Long.class).orElse(0L);
        if (n > 0) return;
        String sql = "INSERT INTO cloud_steer_state(account_id, session_id, next_pos) VALUES (?, ?, 1)";
        if ("postgresql".equals(db.dialect().dialectId())) {
            db.execute(sql + " ON CONFLICT (account_id, session_id) DO NOTHING",
                key.accountId(), key.sessionId());
        } else {
            try {
                db.execute(sql, key.accountId(), key.sessionId());
            } catch (RuntimeException ignored) {
                // 已存在
            }
        }
    }

    @Override
    public SteerNote offer(SessionKey key, String text) {
        if (key == null || text == null || text.isBlank()) return null;
        String clipped = text.length() > SteerMailbox.MAX_TEXT_CHARS
            ? text.substring(0, SteerMailbox.MAX_TEXT_CHARS) : text;
        synchronized (this) {
            ensureState(key);
            int size = db.query("SELECT COUNT(*) AS n FROM cloud_steer_note "
                    + "WHERE account_id = ? AND session_id = ?", key.accountId(), key.sessionId())
                .one(Long.class).orElse(0L).intValue();
            if (size >= SteerMailbox.MAX_PER_SESSION) return null;
            long pos;
            if ("postgresql".equals(db.dialect().dialectId())) {
                pos = db.query("UPDATE cloud_steer_state SET next_pos = next_pos + 1 "
                        + "WHERE account_id = ? AND session_id = ? RETURNING next_pos - 1",
                    key.accountId(), key.sessionId()).one(Long.class).orElse(1L);
            } else {
                pos = db.query("SELECT next_pos FROM cloud_steer_state "
                        + "WHERE account_id = ? AND session_id = ?", key.accountId(), key.sessionId())
                    .one(Long.class).orElse(1L);
                db.execute("UPDATE cloud_steer_state SET next_pos = ? "
                        + "WHERE account_id = ? AND session_id = ?",
                    pos + 1, key.accountId(), key.sessionId());
            }
            String id = "st-" + UUID.randomUUID();
            db.execute("INSERT INTO cloud_steer_note(account_id, session_id, id, pos, text) "
                    + "VALUES (?, ?, ?, ?, ?)",
                key.accountId(), key.sessionId(), id, pos, clipped);
            return new SteerNote(id, clipped);
        }
    }

    @Override
    public List<SteerNote> drain(SessionKey key) {
        if (key == null) return List.of();
        synchronized (this) {
            var out = new ArrayList<SteerNote>();
            for (Row row : db.query("SELECT id, text FROM cloud_steer_note "
                    + "WHERE account_id = ? AND session_id = ? ORDER BY pos",
                key.accountId(), key.sessionId()).list(Row.class)) {
                out.add(new SteerNote(row.asString("id"), row.asString("text")));
            }
            if (!out.isEmpty()) {
                db.execute("DELETE FROM cloud_steer_note WHERE account_id = ? AND session_id = ?",
                    key.accountId(), key.sessionId());
            }
            return List.copyOf(out);
        }
    }

    @Override
    public int size(SessionKey key) {
        if (key == null) return 0;
        return db.query("SELECT COUNT(*) AS n FROM cloud_steer_note "
                + "WHERE account_id = ? AND session_id = ?", key.accountId(), key.sessionId())
            .one(Long.class).orElse(0L).intValue();
    }

    @Override
    public void clear(SessionKey key) {
        if (key != null) {
            db.execute("DELETE FROM cloud_steer_note WHERE account_id = ? AND session_id = ?",
                key.accountId(), key.sessionId());
            db.execute("DELETE FROM cloud_steer_state WHERE account_id = ? AND session_id = ?",
                key.accountId(), key.sessionId());
        }
    }
}
