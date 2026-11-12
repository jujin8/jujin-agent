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
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 会话事件流的 Postgres 实现 —— 多副本安全的逐事件表。
 *
 * <p>旧版把整个会话 JSONL 放在 `cloud_session.events` 一行里：两个副本同时 append
 * 会互相覆盖（最后写的赢），单行既是锁瓶颈也是丢事件点。现在：
 * <ul>
 *   <li>事件逐行写 `cloud_session_event`，主键 `(account_id, session_id, seq)`；</li>
 *   <li>`nextSeq` 在事务里 `SELECT ... FOR UPDATE` 会话行，跨副本串行分配；</li>
 *   <li>append 先查同 seq 是否已存在，重复写幂等；</li>
 *   <li>启动时把旧 `cloud_session.events` JSONL 拆成事件行（升级兼容）。</li>
 * </ul>
 */
public final class PostgresSessionStore implements SessionStorePort {

    private final Database db;

    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyyMM");

    public PostgresSessionStore(CloudDatabase database) {
        this.db = database.db();
        migrateLegacyJsonl();
        migrateBaseEventTable();
        ensurePartition(YearMonth.now(ZoneOffset.UTC).format(MONTH));
    }

    /** 每月一个普通表，H2/Postgres 通用；Postgres 也可在后续改成原生分区。 */
    private static String table(String month) {
        return "cloud_session_event_" + month;
    }

    private static String monthOf(long at) {
        long ts = at > 0 ? at : System.currentTimeMillis();
        return YearMonth.from(Instant.ofEpochMilli(ts).atZone(ZoneOffset.UTC)).format(MONTH);
    }

    private void ensurePartition(String month) {
        String t = table(month);
        db.execute("CREATE TABLE IF NOT EXISTS " + t + " ("
            + "account_id TEXT NOT NULL, session_id TEXT NOT NULL, seq BIGINT NOT NULL, "
            + "type TEXT NOT NULL, at BIGINT NOT NULL, data TEXT NOT NULL, "
            + "PRIMARY KEY (account_id, session_id, seq))");
        long n = db.query("SELECT COUNT(*) AS n FROM cloud_session_event_partition WHERE partition_month = ?",
            month).one(Long.class).orElse(0L);
        if (n == 0) {
            db.execute("INSERT INTO cloud_session_event_partition(partition_month, created_at) VALUES (?, ?)",
                month, System.currentTimeMillis());
        }
    }

    /** 事件表：V3 基表（迁移后为空）+ 该会话实际出现过的月分区（裁剪）。 */
    private List<String> eventTables(String accountId, String sessionId) {
        var out = new ArrayList<String>();
        out.add("cloud_session_event");
        for (Row r : db.query("SELECT partition_month FROM cloud_session_event_month "
                + "WHERE account_id = ? AND session_id = ? ORDER BY partition_month",
                accountId, sessionId).list(Row.class)) {
            out.add(table(r.string("partition_month")));
        }
        return out;
    }

    /** 记一条“该会话在这个月有事件”，供读取时裁剪分区。 */
    private void indexMonth(String accountId, String sessionId, String month) {
        long n = db.query("SELECT COUNT(*) AS n FROM cloud_session_event_month "
                + "WHERE account_id = ? AND session_id = ? AND partition_month = ?",
                accountId, sessionId, month).one(Long.class).orElse(0L);
        if (n == 0) {
            db.execute("INSERT INTO cloud_session_event_month(account_id, session_id, partition_month) "
                + "VALUES (?, ?, ?)", accountId, sessionId, month);
        }
    }

    private record SessionRow(String meta, String queue, long liveAt, long progressAt,
                              long seq, long updatedAt) {
    }

    private SessionRow row(String accountId, String sessionId) {
        return db.query("SELECT meta, queue, live_at, progress_at, seq, updated_at "
                + "FROM cloud_session WHERE account_id = ? AND session_id = ?", accountId, sessionId)
            .one(Row.class)
            .map(r -> new SessionRow(r.string("meta"), r.string("queue"),
                r.longValue("live_at"), r.longValue("progress_at"),
                r.longValue("seq"), r.longValue("updated_at")))
            .orElse(null);
    }

    private void ensureRow(String accountId, String sessionId) {
        if (row(accountId, sessionId) != null) return;
        db.execute("INSERT INTO cloud_session(account_id, session_id, events, meta, queue, "
                + "live_at, progress_at, seq, updated_at) VALUES (?, ?, '', NULL, NULL, 0, 0, 0, ?)",
            accountId, sessionId, System.currentTimeMillis());
    }

    @Override
    public boolean exists(String accountId, String sessionId) {
        return countEvents(accountId, sessionId) > 0;
    }

    private long countEvents(String accountId, String sessionId) {
        long n = 0;
        for (String t : eventTables(accountId, sessionId)) {
            n += db.query("SELECT COUNT(*) AS n FROM " + t
                    + " WHERE account_id = ? AND session_id = ?", accountId, sessionId)
                .one(Long.class).orElse(0L);
        }
        return n;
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
        synchronized (this) { ensureRow(accountId, sessionId); }
        db.execute("UPDATE cloud_session SET live_at = ?, updated_at = ? "
                + "WHERE account_id = ? AND session_id = ?",
            System.currentTimeMillis(), System.currentTimeMillis(), accountId, sessionId);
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
        var next = new AtomicLong();
        db.transaction(() -> {
            ensureRow(accountId, sessionId);
            // 行锁：多副本同时分配时串行；不是进程内锁。
            long current = db.query("SELECT seq FROM cloud_session WHERE account_id = ? "
                    + "AND session_id = ? FOR UPDATE", accountId, sessionId)
                .one(Long.class).orElse(0L);
            next.set(current + 1);
            db.execute("UPDATE cloud_session SET seq = ?, updated_at = ? "
                    + "WHERE account_id = ? AND session_id = ?",
                next.get(), System.currentTimeMillis(), accountId, sessionId);
        });
        return next.get();
    }

    @Override
    public void append(String accountId, String sessionId, EventProtocol.Envelope envelope) {
        String month = monthOf(envelope.at());
        synchronized (this) {
            ensurePartition(month);
            indexMonth(accountId, sessionId, month);
        }
        String t = table(month);
        db.transaction(() -> {
            ensureRow(accountId, sessionId);
            boolean exists = db.query("SELECT COUNT(*) AS n FROM " + t
                    + " WHERE account_id = ? AND session_id = ? AND seq = ?",
                    accountId, sessionId, envelope.seq()).one(Long.class).orElse(0L) > 0;
            if (exists) return;
            db.execute("INSERT INTO " + t + "(account_id, session_id, seq, type, at, data) "
                    + "VALUES (?, ?, ?, ?, ?, ?)",
                accountId, sessionId, envelope.seq(), envelope.type(), envelope.at(),
                JsonUtils.stringify(envelope.data()));
            boolean progress = com.jujin.agent.runtime.event.SessionEventType
                .isProgressSignal(envelope.type(), envelope.data());
            db.execute("UPDATE cloud_session SET seq = CASE WHEN seq < ? THEN ? ELSE seq END, "
                    + "progress_at = CASE WHEN ? THEN ? ELSE progress_at END, updated_at = ? "
                    + "WHERE account_id = ? AND session_id = ?",
                envelope.seq(), envelope.seq(), progress, System.currentTimeMillis(),
                System.currentTimeMillis(), accountId, sessionId);
        });
    }

    @Override
    public boolean compactIfNeeded(String accountId, String sessionId) {
        return false; // 事件表不需要文件式压缩；归档任务另行处理
    }

    @Override
    public List<EventProtocol.Envelope> events(String accountId, String sessionId) {
        var out = new ArrayList<EventProtocol.Envelope>();
        for (String t : eventTables(accountId, sessionId)) {
            out.addAll(db.query("SELECT seq, type, at, data FROM " + t
                    + " WHERE account_id = ? AND session_id = ?", accountId, sessionId)
                .list(Row.class).stream().map(PostgresSessionStore::toEnvelope).toList());
        }
        out.sort(java.util.Comparator.comparingLong(EventProtocol.Envelope::seq));
        return List.copyOf(out);
    }

    @Override
    public List<EventProtocol.Envelope> eventsAfter(String accountId, String sessionId, long after) {
        return events(accountId, sessionId).stream().filter(e -> e.seq() > after).toList();
    }

    @Override
    public List<SessionStore.Meta> sessions(String accountId) {
        var out = new ArrayList<SessionStore.Meta>();
        for (Row r : db.query("SELECT session_id, updated_at FROM cloud_session "
                + "WHERE account_id = ? ORDER BY updated_at DESC", accountId).list(Row.class)) {
            String sid = r.string("session_id");
            out.add(new SessionStore.Meta(sid, null,
                Instant.ofEpochMilli(r.longValue("updated_at")),
                Instant.ofEpochMilli(r.longValue("updated_at")),
                visible(accountId, sid), turnState(accountId, sid),
                (int) countEvents(accountId, sid)));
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
        synchronized (this) { ensureRow(accountId, sessionId); }
        JsonObject meta = JsonUtils.object();
        meta.put("visible", visible);
        meta.put("updatedAt", Instant.now().toString());
        db.execute("UPDATE cloud_session SET meta = ?, updated_at = ? "
                + "WHERE account_id = ? AND session_id = ?",
            JsonUtils.stringify(meta), System.currentTimeMillis(), accountId, sessionId);
    }

    @Override
    public void saveQueue(String accountId, String sessionId, SessionStore.SavedQueue queue) {
        synchronized (this) { ensureRow(accountId, sessionId); }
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
        for (Row r : db.query("SELECT account_id, session_id FROM cloud_session "
                + "WHERE queue IS NOT NULL").list(Row.class)) {
            String accountId = r.string("account_id");
            String sessionId = r.string("session_id");
            var q = loadQueue(accountId, sessionId);
            if (!q.empty()) out.add(new SessionStore.PendingQueue(accountId, sessionId, q));
        }
        return out;
    }

    /**
     * 尝试取得归档选主租约。只有 CAS/过期抢占成功的副本能执行归档。
     *
     * @param owner 副本标识（host:pid:uuid）
     * @param ttlMs 租约时长；归档通常很快，但留足余量避免半途被抢
     */
    public boolean acquireArchiveLease(String owner, long ttlMs) {
        long now = System.currentTimeMillis();
        long expires = now + Math.max(1, ttlMs);
        var acquired = new boolean[1];
        db.transaction(() -> {
            var current = db.query("SELECT owner, expires_at FROM cloud_archive_lease "
                    + "WHERE lease_id = 'session-archive'").one(Row.class).orElse(null);
            if (current == null) {
                db.execute("INSERT INTO cloud_archive_lease(lease_id, owner, expires_at) "
                    + "VALUES ('session-archive', ?, ?)", owner, expires);
                acquired[0] = true;
                return;
            }
            long currentExpires = current.longValue("expires_at");
            String currentOwner = current.string("owner");
            if (currentExpires > now && !owner.equals(currentOwner)) {
                acquired[0] = false;
                return;
            }
            int rows = db.execute("UPDATE cloud_archive_lease SET owner = ?, expires_at = ? "
                    + "WHERE lease_id = 'session-archive' AND (expires_at <= ? OR owner = ?)",
                owner, expires, now, owner).rows();
            acquired[0] = rows > 0;
        });
        return acquired[0];
    }

    /** 释放归档租约；不是当前 owner 时 no-op。 */
    public void releaseArchiveLease(String owner) {
        db.execute("UPDATE cloud_archive_lease SET expires_at = 0 "
            + "WHERE lease_id = 'session-archive' AND owner = ?", owner);
    }

    /** V3→V4：把旧基表事件搬到按月分区，然后清空基表（基表保留给旧读取路径）。 */
    private void migrateBaseEventTable() {
        try {
            var rows = db.query("SELECT account_id, session_id, seq, type, at, data "
                    + "FROM cloud_session_event").list(Row.class);
            for (Row r : rows) {
                String accountId = r.string("account_id");
                String sessionId = r.string("session_id");
                long seq = r.longValue("seq");
                long at = r.longValue("at");
                String month = monthOf(at);
                ensurePartition(month);
                indexMonth(accountId, sessionId, month);
                String t = table(month);
                long n = db.query("SELECT COUNT(*) AS n FROM " + t
                        + " WHERE account_id = ? AND session_id = ? AND seq = ?",
                        accountId, sessionId, seq).one(Long.class).orElse(0L);
                if (n == 0) {
                    db.execute("INSERT INTO " + t + "(account_id, session_id, seq, type, at, data) "
                            + "VALUES (?, ?, ?, ?, ?, ?)",
                        accountId, sessionId, seq, r.string("type"), at, r.string("data"));
                }
            }
            if (!rows.isEmpty()) db.execute("DELETE FROM cloud_session_event");
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(PostgresSessionStore.class)
                .warn("[cloud] cloud_session_event 基表迁移跳过: {}", e.getMessage());
        }
    }

    /**
     * 归档早于“当前月 - retentionMonths”的完整月分区：复制到归档表后删除分区。
     *
     * @return 归档的事件行数
     */
    public int archiveOldPartitions(int retentionMonths) {
        int months = Math.max(1, retentionMonths);
        String cutoff = YearMonth.now(ZoneOffset.UTC).minusMonths(months).format(MONTH);
        int archived = 0;
        for (Row r : db.query("SELECT partition_month FROM cloud_session_event_partition "
                + "WHERE partition_month < ? ORDER BY partition_month", cutoff).list(Row.class)) {
            String month = r.string("partition_month");
            String t = table(month);
            long now = System.currentTimeMillis();
            int rows = db.execute("INSERT INTO cloud_session_event_archive"
                    + "(account_id, session_id, seq, type, at, data, archived_at) "
                    + "SELECT e.account_id, e.session_id, e.seq, e.type, e.at, e.data, ? "
                    + "FROM " + t + " e WHERE NOT EXISTS (SELECT 1 FROM cloud_session_event_archive a "
                    + "WHERE a.account_id = e.account_id AND a.session_id = e.session_id "
                    + "AND a.seq = e.seq)", now).rows();
            archived += Math.max(0, rows);
            db.execute("DROP TABLE IF EXISTS " + t);
            db.execute("DELETE FROM cloud_session_event_month WHERE partition_month = ?", month);
            db.execute("DELETE FROM cloud_session_event_partition WHERE partition_month = ?", month);
        }
        return archived;
    }

    /** 旧版升级：把 cloud_session.events 的 JSONL 拆成事件行，然后清空该列。 */
    private void migrateLegacyJsonl() {
        try {
            for (Row r : db.query("SELECT account_id, session_id, events, seq FROM cloud_session "
                    + "WHERE events IS NOT NULL AND events <> ''").list(Row.class)) {
                String accountId = r.string("account_id");
                String sessionId = r.string("session_id");
                long maxSeq = r.longValue("seq");
                for (String line : r.string("events").split("\\R")) {
                    if (line.isBlank()) continue;
                    try {
                        var e = parse(line);
                        if (e == null) continue;
                        long n = db.query("SELECT COUNT(*) AS n FROM cloud_session_event "
                                + "WHERE account_id = ? AND session_id = ? AND seq = ?",
                                accountId, sessionId, e.seq()).one(Long.class).orElse(0L);
                        if (n == 0) {
                            db.execute("INSERT INTO cloud_session_event(account_id, session_id, "
                                    + "seq, type, at, data) VALUES (?, ?, ?, ?, ?, ?)",
                                accountId, sessionId, e.seq(), e.type(), e.at(),
                                JsonUtils.stringify(e.data()));
                        }
                        maxSeq = Math.max(maxSeq, e.seq());
                    } catch (RuntimeException ignored) {
                        // 单行坏事件跳过
                    }
                }
                db.execute("UPDATE cloud_session SET events = '', seq = ? "
                        + "WHERE account_id = ? AND session_id = ?", maxSeq, accountId, sessionId);
            }
        } catch (RuntimeException e) {
            // 升级迁移失败不阻断启动；旧列仍可读（append 会开始写新表），但需告警
            org.slf4j.LoggerFactory.getLogger(PostgresSessionStore.class)
                .warn("[cloud] cloud_session JSONL 迁移跳过: {}", e.getMessage());
        }
    }

    private static EventProtocol.Envelope toEnvelope(Row r) {
        try {
            JsonObject data = JsonUtils.parseObject(r.string("data"));
            Map<String, Object> map = data == null ? Map.of() : data.toMap();
            return new EventProtocol.Envelope(EventProtocol.VERSION, r.longValue("seq"),
                r.string("type"), r.longValue("at"), map);
        } catch (RuntimeException e) {
            return new EventProtocol.Envelope(EventProtocol.VERSION, r.longValue("seq"),
                r.string("type"), r.longValue("at"), Map.of());
        }
    }

    private static EventProtocol.Envelope parse(String line) {
        JsonObject o = JsonUtils.parseObject(line);
        if (o == null) return null;
        int v = o.getInt("v") == null ? EventProtocol.VERSION : o.getInt("v");
        long seq = o.getLong("seq") == null ? 0 : o.getLong("seq");
        String type = o.getString("type");
        long at = o.getLong("at") == null ? 0 : o.getLong("at");
        var dataObj = o.getObject("data");
        return new EventProtocol.Envelope(v, seq, type, at,
            dataObj == null ? Map.of() : dataObj.toMap());
    }
}
