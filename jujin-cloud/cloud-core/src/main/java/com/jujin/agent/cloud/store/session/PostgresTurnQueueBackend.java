package com.jujin.agent.cloud.store.session;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.harness.loop.TurnQueue;
import com.jujin.agent.harness.loop.TurnQueueBackend;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

import java.util.ArrayList;
import java.util.List;

/** 跨副本输入队列：每项一行，位置由共享 state 表分配。 */
public final class PostgresTurnQueueBackend implements TurnQueueBackend {

    private final Database db;

    public PostgresTurnQueueBackend(CloudDatabase database) {
        this.db = database.db();
    }

    private void ensureState(SessionKey key) {
        long n = db.query("SELECT COUNT(*) AS n FROM cloud_turn_queue_state "
                + "WHERE account_id = ? AND session_id = ?",
            key.accountId(), key.sessionId()).one(Long.class).orElse(0L);
        if (n > 0) return;
        String sql = "INSERT INTO cloud_turn_queue_state(account_id, session_id, paused, next_pos, "
            + "front_pos, queued) VALUES (?, ?, 0, 1, 0, 0)";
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
    public int offer(TurnQueue.Item item) {
        var key = SessionKey.of(item.accountId(), item.sessionId());
        ensureState(key);
        synchronized (this) {
            long pos;
            if ("postgresql".equals(db.dialect().dialectId())) {
                pos = db.query("UPDATE cloud_turn_queue_state SET next_pos = next_pos + 1, "
                        + "queued = queued + 1 WHERE account_id = ? AND session_id = ? "
                        + "AND queued < ? RETURNING next_pos - 1",
                    key.accountId(), key.sessionId(), TurnQueue.MAX_PER_SESSION)
                    .one(Long.class).orElse(-1L);
                if (pos < 0) return -1;
            } else {
                int queued = db.query("SELECT queued FROM cloud_turn_queue_state "
                        + "WHERE account_id = ? AND session_id = ?", key.accountId(), key.sessionId())
                    .one(Integer.class).orElse(0);
                if (queued >= TurnQueue.MAX_PER_SESSION) return -1;
                pos = db.query("SELECT next_pos FROM cloud_turn_queue_state "
                        + "WHERE account_id = ? AND session_id = ?", key.accountId(), key.sessionId())
                    .one(Long.class).orElse(1L);
                db.execute("UPDATE cloud_turn_queue_state SET next_pos = ?, queued = queued + 1 "
                        + "WHERE account_id = ? AND session_id = ?",
                    pos + 1, key.accountId(), key.sessionId());
            }
            db.execute("INSERT INTO cloud_turn_queue(account_id, session_id, pos, message, hitl, at, written) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                key.accountId(), key.sessionId(), pos, item.message(), item.hitl() ? 1 : 0,
                item.at(), item.messageWritten() ? 1 : 0);
            return size(key);
        }
    }

    @Override
    public void offerFront(TurnQueue.Item item) {
        var key = SessionKey.of(item.accountId(), item.sessionId());
        ensureState(key);
        synchronized (this) {
            long pos;
            if ("postgresql".equals(db.dialect().dialectId())) {
                pos = db.query("UPDATE cloud_turn_queue_state SET front_pos = front_pos - 1, "
                        + "queued = queued + 1 WHERE account_id = ? AND session_id = ? "
                        + "AND queued < ? RETURNING front_pos",
                    key.accountId(), key.sessionId(), TurnQueue.MAX_PER_SESSION)
                    .one(Long.class).orElse(Long.MIN_VALUE);
                if (pos == Long.MIN_VALUE) return;
            } else {
                int queued = db.query("SELECT queued FROM cloud_turn_queue_state "
                        + "WHERE account_id = ? AND session_id = ?", key.accountId(), key.sessionId())
                    .one(Integer.class).orElse(0);
                if (queued >= TurnQueue.MAX_PER_SESSION) return;
                pos = db.query("SELECT front_pos FROM cloud_turn_queue_state "
                        + "WHERE account_id = ? AND session_id = ?", key.accountId(), key.sessionId())
                    .one(Long.class).orElse(0L) - 1;
                db.execute("UPDATE cloud_turn_queue_state SET front_pos = ?, queued = queued + 1 "
                        + "WHERE account_id = ? AND session_id = ?",
                    pos, key.accountId(), key.sessionId());
            }
            db.execute("INSERT INTO cloud_turn_queue(account_id, session_id, pos, message, hitl, at, written) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                key.accountId(), key.sessionId(), pos, item.message(), item.hitl() ? 1 : 0,
                item.at(), item.messageWritten() ? 1 : 0);
        }
    }

    @Override
    public void pause(SessionKey key) {
        setPaused(key, true);
    }

    @Override public void resume(SessionKey key) { setPaused(key, false); }

    private void setPaused(SessionKey key, boolean paused) {
        if (key == null) return;
        ensureState(key);
        db.execute("UPDATE cloud_turn_queue_state SET paused = ? WHERE account_id = ? AND session_id = ?",
            paused ? 1 : 0, key.accountId(), key.sessionId());
    }

    @Override
    public boolean isPaused(SessionKey key) {
        return key != null && db.query("SELECT paused FROM cloud_turn_queue_state "
                + "WHERE account_id = ? AND session_id = ?", key.accountId(), key.sessionId())
            .one(Integer.class).orElse(0) == 1;
    }

    @Override
    public TurnQueue.Item poll(SessionKey key) {
        if (key == null || isPaused(key)) return null;
        synchronized (this) {
            var row = db.query("SELECT pos, message, hitl, at, written FROM cloud_turn_queue "
                    + "WHERE account_id = ? AND session_id = ? ORDER BY pos LIMIT 1",
                    key.accountId(), key.sessionId()).one(Row.class).orElse(null);
            if (row == null) return null;
            db.execute("DELETE FROM cloud_turn_queue WHERE account_id = ? AND session_id = ? AND pos = ?",
                key.accountId(), key.sessionId(), row.asLong("pos"));
            db.execute("UPDATE cloud_turn_queue_state SET queued = CASE WHEN queued > 0 "
                    + "THEN queued - 1 ELSE 0 END WHERE account_id = ? AND session_id = ?",
                key.accountId(), key.sessionId());
            return new TurnQueue.Item(key.accountId(), key.sessionId(), row.asString("message"),
                row.asInt("hitl") != null && row.asInt("hitl") == 1, row.asLong("at"),
                row.asInt("written") != null && row.asInt("written") == 1);
        }
    }

    @Override
    public int size(SessionKey key) {
        if (key == null) return 0;
        return db.query("SELECT COUNT(*) AS n FROM cloud_turn_queue "
                + "WHERE account_id = ? AND session_id = ?", key.accountId(), key.sessionId())
            .one(Long.class).orElse(0L).intValue();
    }

    @Override
    public void restore(String accountId, String sessionId, List<TurnQueue.Item> items, boolean wasPaused) {
        if (accountId == null || sessionId == null) return;
        var key = SessionKey.of(accountId, sessionId);
        synchronized (this) {
            db.execute("DELETE FROM cloud_turn_queue WHERE account_id = ? AND session_id = ?",
                accountId, sessionId);
            ensureState(key);
            long pos = 1;
            for (var it : items) {
                if (pos > TurnQueue.MAX_PER_SESSION) break;
                db.execute("INSERT INTO cloud_turn_queue(account_id, session_id, pos, message, hitl, at, written) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    accountId, sessionId, pos++, it.message(), it.hitl() ? 1 : 0,
                    it.at(), it.messageWritten() ? 1 : 0);
            }
            db.execute("UPDATE cloud_turn_queue_state SET paused = 1, next_pos = ?, front_pos = 0, "
                    + "queued = ? WHERE account_id = ? AND session_id = ?",
                pos, Math.min(TurnQueue.MAX_PER_SESSION, items.size()), accountId, sessionId);
        }
    }

    @Override
    public void clear(SessionKey key) {
        if (key == null) return;
        db.execute("DELETE FROM cloud_turn_queue WHERE account_id = ? AND session_id = ?",
            key.accountId(), key.sessionId());
        db.execute("DELETE FROM cloud_turn_queue_state WHERE account_id = ? AND session_id = ?",
            key.accountId(), key.sessionId());
    }

    @Override
    public List<TurnQueue.Item> peekAll(SessionKey key) {
        if (key == null) return List.of();
        var out = new ArrayList<TurnQueue.Item>();
        for (Row row : db.query("SELECT message, hitl, at, written FROM cloud_turn_queue "
                + "WHERE account_id = ? AND session_id = ? ORDER BY pos", key.accountId(), key.sessionId())
            .list(Row.class)) {
            out.add(new TurnQueue.Item(key.accountId(), key.sessionId(), row.asString("message"),
                row.asInt("hitl") != null && row.asInt("hitl") == 1, row.asLong("at"),
                row.asInt("written") != null && row.asInt("written") == 1));
        }
        return List.copyOf(out);
    }
}
