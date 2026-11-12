package com.jujin.agent.cloud.store;

import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 会话事件流的 Postgres 实现（共享表，行锁由单实例 synchronized 先兜住）。
 *
 * <p>一行一个会话：事件按 JSONL 文本保存，元数据/队列/心跳是独立列。这样
 * `SessionStorePort` 的语义（seq 幂等、三态、队列）不依赖 SQLite 文件，换库不改
 * SessionRecorder/SessionHub。多副本并发写需要把 {@link #append} 改成
 * `SELECT ... FOR UPDATE` 或事件表逐行插入；当前先保证单副本正确。
 */
public final class PostgresSessionStore implements SessionStorePort {

    private final Database db;
    private final Object lock = new Object();

    public PostgresSessionStore(CloudDatabase database) {
        this.db = database.db();
    }

    private record SessionRow(String events, String meta, String queue,
                              long liveAt, long progressAt, long seq, long updatedAt) {
    }

    private SessionRow row(String accountId, String sessionId) {
        return db.query("SELECT events, meta, queue, live_at, progress_at, seq, updated_at "
                + "FROM cloud_session WHERE account_id = ? AND session_id = ?", accountId, sessionId)
            .one(Row.class)
            .map(r -> new SessionRow(
                nullTo(r.string("events"), ""), r.string("meta"), r.string("queue"),
                r.longValue("live_at"), r.longValue("progress_at"),
                r.longValue("seq"), r.longValue("updated_at")))
            .orElse(null);
    }

    private void ensureRow(String accountId, String sessionId) {
        if (row(accountId, sessionId) != null) return;
        db.execute("INSERT INTO cloud_session(account_id, session_id, events, meta, queue, "
                + "live_at, progress_at, seq, updated_at) VALUES (?, ?, ?, NULL, NULL, 0, 0, 0, ?)",
            accountId, sessionId, "", System.currentTimeMillis());
    }

    @Override
    public boolean exists(String accountId, String sessionId) {
        var r = row(accountId, sessionId);
        return r != null && !r.events().isEmpty();
    }

    @Override
    public boolean visible(String accountId, String sessionId) {
        var r = row(accountId, sessionId);
        if (r == null || r.meta() == null) return true;
        try {
            return !Boolean.FALSE.equals(JsonUtils.parseObject(r.meta()).getBoolean("visible"));
        } catch (RuntimeException e) {
            return true;
        }
    }

    @Override
    public boolean live(String accountId, String sessionId, long staleAfterMs) {
        var r = row(accountId, sessionId);
        return r != null && r.liveAt() > 0
            && System.currentTimeMillis() - r.liveAt() <= staleAfterMs;
    }

    @Override
    public void heartbeat(String accountId, String sessionId) {
        synchronized (lock) {
            ensureRow(accountId, sessionId);
            db.execute("UPDATE cloud_session SET live_at = ?, updated_at = ? "
                    + "WHERE account_id = ? AND session_id = ?",
                System.currentTimeMillis(), System.currentTimeMillis(), accountId, sessionId);
        }
    }

    @Override
    public void markDead(String accountId, String sessionId) {
        db.execute("UPDATE cloud_session SET live_at = 0 WHERE account_id = ? AND session_id = ?",
            accountId, sessionId);
    }

    @Override
    public long idleMs(String accountId, String sessionId, long now) {
        var r = row(accountId, sessionId);
        return r == null || r.progressAt() <= 0 ? -1 : Math.max(0, now - r.progressAt());
    }

    @Override
    public long awaitingSinceMs(String accountId, String sessionId) {
        var all = events(accountId, sessionId);
        for (int i = all.size() - 1; i >= 0; i--) {
            var e = all.get(i);
            if (!"turn_state".equals(e.type())) continue;
            Object st = e.data() == null ? null : e.data().get("state");
            return "AWAITING_USER".equalsIgnoreCase(String.valueOf(st)) ? e.at() : -1;
        }
        return -1;
    }

    @Override
    public SessionStore.TurnState turnState(String accountId, String sessionId) {
        SessionStore.TurnState state = SessionStore.TurnState.IDLE;
        for (var e : events(accountId, sessionId)) {
            if (!"turn_state".equals(e.type())) continue;
            Object v = e.data().get("state");
            if (v != null) {
                try {
                    state = SessionStore.TurnState.valueOf(String.valueOf(v).toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException ignored) {
                    // 协议扩容容错
                }
            }
        }
        if (state == SessionStore.TurnState.RUNNING
                && !live(accountId, sessionId, SessionStore.LIVE_STALE_MS)) {
            return SessionStore.TurnState.INTERRUPTED;
        }
        return state;
    }

    @Override
    public SessionStore.State state(String accountId, String sessionId, long staleAfterMs) {
        return new SessionStore.State(exists(accountId, sessionId), visible(accountId, sessionId),
            live(accountId, sessionId, staleAfterMs));
    }

    @Override
    public long currentSeq(String accountId, String sessionId) {
        var r = row(accountId, sessionId);
        return r == null ? 0 : r.seq();
    }

    @Override
    public long nextSeq(String accountId, String sessionId) {
        synchronized (lock) {
            ensureRow(accountId, sessionId);
            var r = row(accountId, sessionId);
            long seq = (r == null ? 0 : r.seq()) + 1;
            db.execute("UPDATE cloud_session SET seq = ?, updated_at = ? "
                    + "WHERE account_id = ? AND session_id = ?",
                seq, System.currentTimeMillis(), accountId, sessionId);
            return seq;
        }
    }

    @Override
    public void append(String accountId, String sessionId, EventProtocol.Envelope envelope) {
        synchronized (lock) {
            ensureRow(accountId, sessionId);
            var r = row(accountId, sessionId);
            var existing = r == null ? List.<EventProtocol.Envelope>of() : parseEvents(r.events());
            for (var e : existing) {
                if (e.seq() == envelope.seq()) return; // 按 seq 幂等
            }
            var sb = new StringBuilder(r == null ? "" : r.events());
            sb.append(JsonUtils.stringify(envelope.toMap())).append('\n');
            long progress = r == null ? 0 : r.progressAt();
            if (com.jujin.agent.runtime.event.SessionEventType
                    .isProgressSignal(envelope.type(), envelope.data())) {
                progress = System.currentTimeMillis();
            }
            long seq = Math.max(r == null ? 0 : r.seq(), envelope.seq());
            db.execute("UPDATE cloud_session SET events = ?, seq = ?, progress_at = ?, updated_at = ? "
                    + "WHERE account_id = ? AND session_id = ?",
                sb.toString(), seq, progress, System.currentTimeMillis(), accountId, sessionId);
        }
    }

    @Override
    public boolean compactIfNeeded(String accountId, String sessionId) {
        return false; // 云端不按文件大小压缩；保留策略交给事件表归档任务
    }

    @Override
    public List<EventProtocol.Envelope> events(String accountId, String sessionId) {
        var r = row(accountId, sessionId);
        return r == null ? List.of() : parseEvents(r.events());
    }

    @Override
    public List<EventProtocol.Envelope> eventsAfter(String accountId, String sessionId, long after) {
        return events(accountId, sessionId).stream().filter(e -> e.seq() > after).toList();
    }

    @Override
    public List<SessionStore.Meta> sessions(String accountId) {
        var out = new ArrayList<SessionStore.Meta>();
        for (var r : db.query("SELECT session_id, events, meta, updated_at FROM cloud_session "
                + "WHERE account_id = ? ORDER BY updated_at DESC", accountId)
            .list(Row.class)) {
            String sid = r.string("session_id");
            var events = parseEvents(nullTo(r.string("events"), ""));
            out.add(new SessionStore.Meta(sid, null,
                Instant.ofEpochMilli(r.longValue("updated_at")),
                Instant.ofEpochMilli(r.longValue("updated_at")),
                visible(accountId, sid), turnState(accountId, sid), events.size()));
        }
        return out;
    }

    @Override
    public List<SessionStore.Message> messages(String accountId, String sessionId) {
        var out = new ArrayList<SessionStore.Message>();
        for (var e : events(accountId, sessionId)) {
            if (!"message".equals(e.type())) continue;
            Object role = e.data().get("role");
            Object text = e.data().get("text");
            out.add(new SessionStore.Message(role == null ? "" : String.valueOf(role),
                text == null ? "" : String.valueOf(text), e.at()));
        }
        return out;
    }

    @Override
    public void setVisible(String accountId, String sessionId, boolean visible) {
        synchronized (lock) {
            ensureRow(accountId, sessionId);
            JsonObject meta = JsonUtils.object();
            meta.put("visible", visible);
            meta.put("updatedAt", Instant.now().toString());
            db.execute("UPDATE cloud_session SET meta = ?, updated_at = ? "
                    + "WHERE account_id = ? AND session_id = ?",
                JsonUtils.stringify(meta), System.currentTimeMillis(), accountId, sessionId);
        }
    }

    @Override
    public void saveQueue(String accountId, String sessionId, SessionStore.SavedQueue queue) {
        synchronized (lock) {
            ensureRow(accountId, sessionId);
            String json = null;
            if (queue != null && !queue.empty()) {
                var root = JsonUtils.object();
                root.put("paused", queue.paused());
                JsonArray arr = root.newArray("items");
                for (var it : queue.items()) {
                    JsonObject o = arr.addObject();
                    o.put("message", it.message());
                    o.put("hitl", it.hitl());
                    o.put("at", it.at());
                    o.put("written", it.messageWritten());
                }
                json = JsonUtils.stringify(root);
            }
            db.execute("UPDATE cloud_session SET queue = ?, updated_at = ? "
                    + "WHERE account_id = ? AND session_id = ?",
                json, System.currentTimeMillis(), accountId, sessionId);
        }
    }

    @Override
    public SessionStore.SavedQueue loadQueue(String accountId, String sessionId) {
        var r = row(accountId, sessionId);
        if (r == null || r.queue() == null) return SessionStore.SavedQueue.EMPTY;
        try {
            JsonObject root = JsonUtils.parseObject(r.queue());
            var items = new ArrayList<SessionStore.QueuedItem>();
            JsonArray arr = root.getArray("items");
            if (arr != null) for (int i = 0; i < arr.size(); i++) {
                JsonObject o = arr.getObject(i);
                String text = o.getString("message");
                if (text == null || text.isBlank()) continue;
                items.add(new SessionStore.QueuedItem(text,
                    Boolean.TRUE.equals(o.getBoolean("hitl")),
                    o.getLong("at") == null ? 0L : o.getLong("at"),
                    Boolean.TRUE.equals(o.getBoolean("written"))));
            }
            return new SessionStore.SavedQueue(items,
                Boolean.TRUE.equals(root.getBoolean("paused")));
        } catch (RuntimeException e) {
            return SessionStore.SavedQueue.EMPTY;
        }
    }

    @Override
    public List<SessionStore.PendingQueue> pendingQueues() {
        var out = new ArrayList<SessionStore.PendingQueue>();
        for (var r : db.query("SELECT account_id, session_id FROM cloud_session "
                + "WHERE queue IS NOT NULL").list(Row.class)) {
            String accountId = r.string("account_id");
            String sessionId = r.string("session_id");
            var q = loadQueue(accountId, sessionId);
            if (!q.empty()) out.add(new SessionStore.PendingQueue(accountId, sessionId, q));
        }
        return out;
    }

    private static List<EventProtocol.Envelope> parseEvents(String jsonl) {
        if (jsonl == null || jsonl.isBlank()) return List.of();
        var out = new ArrayList<EventProtocol.Envelope>();
        for (String line : jsonl.split("\\R")) {
            if (line.isBlank()) continue;
            try {
                JsonObject o = JsonUtils.parseObject(line);
                int v = o.getInt("v") == null ? EventProtocol.VERSION : o.getInt("v");
                long seq = o.getLong("seq") == null ? 0 : o.getLong("seq");
                String type = o.getString("type");
                long at = o.getLong("at") == null ? 0 : o.getLong("at");
                var dataObj = o.getObject("data");
                Map<String, Object> data = dataObj == null ? Map.of() : dataObj.toMap();
                out.add(new EventProtocol.Envelope(v, seq, type, at, data));
            } catch (RuntimeException ignored) {
                // 单行坏事件不阻断整条会话
            }
        }
        return List.copyOf(out);
    }

    private static String nullTo(String value, String fallback) {
        return value == null ? fallback : value;
    }
}
