package com.jujin.agent.data.db;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * **用户定时任务**（Schedule）持久化 —— 每账户一个库，落在 `account.db`。
 *
 * <h2>与 {@code ScheduledTasks} 的区别（别混）</h2>
 * <ul>
 *   <li>{@code ScheduledTasks}：**基础设施**调度（采集/评分/复盘/清理），任务写死在代码里</li>
 *   <li>本类：**用户/agent 创建**的自动化（"每天早上 9 点把 XX 的分析发我"），任务在库里</li>
 * </ul>
 *
 * <h2>为什么按账户</h2>
 * 定时任务是"这个人要的提醒"。放公共库会让两个人的提醒互相可见，也会让删账户删不掉。
 *
 * <h2>触发语义（MVP）</h2>
 * `next_fire_at` 是**认领令牌**：`claimDue` 用单条 CAS（`WHERE next_fire_at = 期望值`）
 * 把到期任务抢下来并置空，抢不到就跳过。这样多进程/多实例不会重复触发，
 * 与 cindy 的 {@code claimDueFire} 是同一个思路（它更完整：还有心跳与僵尸回收）。
 */
public final class ScheduleStore {

    private static final Logger LOG = LoggerFactory.getLogger(ScheduleStore.class);

    private final AccountDatabases databases;

    @Inject
    public ScheduleStore(AccountDatabases databases) {
        this.databases = databases;
    }

    /** 一条定时任务。 */
    public record Schedule(
        String id, String accountId, String name, String prompt, String cron,
        long nextFireAt, boolean paused,
        long createdAt, long lastFiredAt, String lastStatus, String lastError,
        String condition, boolean silentWhenUnchanged, String lastResultHash,
        String lastDataSignature) {}

    /** 一次触发记录。 */
    public record Run(String id, String scheduleId, long firedAt, long finishedAt,
                      boolean ok, String resultText, String error,
                      String status, long heartbeatAt, boolean silent, String skippedReason) {}

    private Database db(String accountId) {
        Database db = databases.forAccount(accountId);
        ensureTables(db);
        return db;
    }

    private void ensureTables(Database db) {
        // 与既有 AttributionStore 同款：per-account 库首次访问时惰性建表
        db.query("""
            CREATE TABLE IF NOT EXISTS schedule (
                id           TEXT PRIMARY KEY,
                account_id   TEXT NOT NULL,
                name         TEXT NOT NULL,
                prompt       TEXT NOT NULL,
                cron         TEXT NOT NULL,
                next_fire_at INTEGER NOT NULL DEFAULT 0,
                paused       INTEGER NOT NULL DEFAULT 0,
                created_at   INTEGER NOT NULL,
                last_fired_at INTEGER NOT NULL DEFAULT 0,
                last_status  TEXT,
                last_error   TEXT,
                -- 触发前置条件：ALWAYS / DATA_CHANGED（见 PreCondition）
                condition    TEXT NOT NULL DEFAULT 'ALWAYS',
                -- 结果无变化时是否静默（不打扰、不计入"新结果"）
                silent_when_unchanged INTEGER NOT NULL DEFAULT 1,
                -- 上次结果的指纹（仅记录，用于排查"两次输出是否同一份"）
                last_result_hash TEXT,
                -- 上次运行时的**数据指纹** —— 前置条件与静默判定都用它
                -- （结果指纹不可靠：LLM 每次措辞都不同，用它判断"没变化"永远不成立）
                last_data_signature TEXT
            )""").execute();
        db.query("CREATE INDEX IF NOT EXISTS idx_schedule_due ON schedule(paused, next_fire_at)")
            .execute();
        db.query("""
            CREATE TABLE IF NOT EXISTS schedule_run (
                id          TEXT PRIMARY KEY,
                schedule_id TEXT NOT NULL,
                fired_at    INTEGER NOT NULL,
                finished_at INTEGER NOT NULL DEFAULT 0,
                ok          INTEGER NOT NULL DEFAULT 0,
                result_text TEXT,
                error       TEXT,
                -- running / ok / failed / skipped / interrupted
                status      TEXT NOT NULL DEFAULT 'running',
                -- 运行期心跳：僵尸判定靠它，而不是靠"跑了多久"
                heartbeat_at INTEGER NOT NULL DEFAULT 0,
                -- 结果与上次无实质差异 → 静默（仍有产出，只是不打扰）
                silent      INTEGER NOT NULL DEFAULT 0,
                skipped_reason TEXT
            )""").execute();
        db.query("CREATE INDEX IF NOT EXISTS idx_run_schedule ON schedule_run(schedule_id, fired_at)")
            .execute();

        // **旧库补列**：`CREATE TABLE IF NOT EXISTS` 不会给已存在的表加列 ——
        // 老版本建的 schedule/schedule_run 缺这些字段，必须幂等补上，
        // 否则升级后第一次写入就报 "no column named condition"（实测踩到）。
        ensureColumns(db, "schedule", Map.of(
            "condition", "TEXT NOT NULL DEFAULT 'ALWAYS'",
            "silent_when_unchanged", "INTEGER NOT NULL DEFAULT 1",
            "last_result_hash", "TEXT",
            "last_data_signature", "TEXT"));
        ensureColumns(db, "schedule_run", Map.of(
            "status", "TEXT NOT NULL DEFAULT 'ok'",
            "heartbeat_at", "INTEGER NOT NULL DEFAULT 0",
            "silent", "INTEGER NOT NULL DEFAULT 0",
            "skipped_reason", "TEXT"));
    }

    /** 幂等补列（SQLite 不支持 ADD COLUMN IF NOT EXISTS，用 PRAGMA 自省）。 */
    private void ensureColumns(Database db, String table, Map<String, String> columns) {
        var existing = new java.util.HashSet<String>();
        for (var r : db.query("PRAGMA table_info(" + table + ")")
                .list(com.jujin.freeway.db.Row.class)) {
            existing.add(r.string("name"));
        }
        columns.forEach((name, ddl) -> {
            if (existing.contains(name)) return;
            try {
                db.query("ALTER TABLE " + table + " ADD COLUMN " + name + " " + ddl).execute();
                LOG.info("[schedule] 补列 {}.{}", table, name);
            } catch (RuntimeException e) {
                LOG.warn("[schedule] 补列失败 {}.{}: {}", table, name, e.getMessage());
            }
        });
    }

    // ── 写 ──────────────────────────────────────────────────

    /** 新建（id 由调用方给，便于日志/工具返回）。 */
    public Schedule create(String accountId, String id, String name, String prompt,
                           String cron, long nextFireAt) {
        return create(accountId, id, name, prompt, cron, nextFireAt, "ALWAYS", true);
    }

    /** 带条件/静默开关的创建。 */
    public Schedule create(String accountId, String id, String name, String prompt,
                           String cron, long nextFireAt, String condition,
                           boolean silentWhenUnchanged) {
        long now = System.currentTimeMillis();
        db(accountId).query("INSERT INTO schedule "
                + "(id, account_id, name, prompt, cron, next_fire_at, paused, created_at, "
                + " condition, silent_when_unchanged) "
                + "VALUES (:id, :acc, :name, :prompt, :cron, :next, 0, :now, :cond, :silent)")
            .param("id", id).param("acc", accountId).param("name", name)
            .param("prompt", prompt).param("cron", cron).param("next", nextFireAt)
            .param("now", now)
            .param("cond", condition == null ? "ALWAYS" : condition)
            .param("silent", silentWhenUnchanged ? 1 : 0)
            .execute();
        return get(accountId, id);
    }

    /** 暂停/恢复（恢复时由调用方传入新的 nextFireAt）。 */
    public boolean setPaused(String accountId, String id, boolean paused, long nextFireAt) {
        var r = db(accountId).query("UPDATE schedule SET paused = :p, next_fire_at = :next "
                + "WHERE id = :id")
            .param("p", paused ? 1 : 0).param("next", paused ? 0 : nextFireAt).param("id", id)
            .execute();
        return r != null && r.rows() > 0;
    }

    public boolean delete(String accountId, String id) {
        var r = db(accountId).query("DELETE FROM schedule WHERE id = :id").param("id", id).execute();
        return r != null && r.rows() > 0;
    }

    /**
     * **认领**一条到期任务：单条 CAS，只有 `next_fire_at` 仍是期望值时才抢到。
     *
     * <p>抢到后置 0（表示"已被认领、尚未重排"）；跑完由 {@link #finish} 写下一个触发时间。
     * 进程中途崩溃留下的 0 由启动时的 {@link #rescheduleOrphans} 兜底。
     */
    public boolean claimDue(String accountId, String id, long expectedNextFireAt) {
        var r = db(accountId).query("UPDATE schedule SET next_fire_at = 0 "
                + "WHERE id = :id AND paused = 0 AND next_fire_at = :expected")
            .param("id", id).param("expected", expectedNextFireAt)
            .execute();
        return r != null && r.rows() > 0;
    }

    /** 触发结束：记录结果并排下一次。 */
    public void finish(String accountId, String id, long nextFireAt, boolean ok, String error) {
        db(accountId).query("UPDATE schedule SET next_fire_at = :next, last_fired_at = :now, "
                + "last_status = :status, last_error = :err WHERE id = :id")
            .param("next", nextFireAt)
            .param("now", System.currentTimeMillis())
            .param("status", ok ? "ok" : "failed")
            .param("err", error)
            .param("id", id)
            .execute();
    }

    public void recordRun(String accountId, Run run) {
        db(accountId).query("INSERT INTO schedule_run "
                + "(id, schedule_id, fired_at, finished_at, ok, result_text, error, "
                + " status, heartbeat_at, silent, skipped_reason) "
                + "VALUES (:id, :sid, :fired, :fin, :ok, :text, :err, :status, :hb, :silent, :skip)")
            .param("id", run.id()).param("sid", run.scheduleId())
            .param("fired", run.firedAt()).param("fin", run.finishedAt())
            .param("ok", run.ok() ? 1 : 0).param("text", run.resultText())
            .param("err", run.error())
            .param("status", run.status()).param("hb", run.heartbeatAt())
            .param("silent", run.silent() ? 1 : 0).param("skip", run.skippedReason())
            .execute();
    }

    /**
     * **开始一次运行**（先落 running 行，再干活）。
     *
     * <p>为什么先写行再跑：崩溃时库里留下 `running` + 心跳，才能被扫出来判为 interrupted。
     * "跑完才写记录"在崩溃时就什么都没留下 —— 用户以为今天没触发。
     */
    public void beginRun(String accountId, String runId, String scheduleId, long firedAt) {
        db(accountId).query("INSERT INTO schedule_run "
                + "(id, schedule_id, fired_at, finished_at, ok, status, heartbeat_at) "
                + "VALUES (:id, :sid, :fired, 0, 0, 'running', :hb)")
            .param("id", runId).param("sid", scheduleId)
            .param("fired", firedAt).param("hb", firedAt)
            .execute();
    }

    /** 运行期心跳续期（僵尸判定靠它，而不是靠"跑了多久"—— 长任务也可能健康）。 */
    public void heartbeat(String accountId, String runId) {
        db(accountId).query("UPDATE schedule_run SET heartbeat_at = :hb "
                + "WHERE id = :id AND status = 'running'")
            .param("hb", System.currentTimeMillis()).param("id", runId)
            .execute();
    }

    /** 一次运行收口（status: ok / failed / skipped / interrupted）。 */
    public void closeRun(String accountId, String runId, String status, boolean ok,
                         String text, String error, boolean silent, String skippedReason) {
        db(accountId).query("UPDATE schedule_run SET finished_at = :fin, status = :status, "
                + "ok = :ok, result_text = :text, error = :err, silent = :silent, "
                + "skipped_reason = :skip WHERE id = :id")
            .param("fin", System.currentTimeMillis())
            .param("status", status).param("ok", ok ? 1 : 0)
            .param("text", text).param("err", error)
            .param("silent", silent ? 1 : 0).param("skip", skippedReason)
            .param("id", runId)
            .execute();
    }

    /**
     * **僵尸回收**：心跳超时的 `running` 行改写为 `interrupted`。
     *
     * <p>触发场景：进程被 kill / 崩溃，`running` 行留在库里 —— 若不清，
     * 这条 schedule 永远"正在进行中"，用户看到永远转圈，也永远不会再触发。
     *
     * @return 被回收的 run 所属 scheduleId（去重）
     */
    public List<String> reclaimZombieRuns(String accountId, long staleBefore) {
        var ids = new java.util.ArrayList<String>();
        for (var r : db(accountId).query("SELECT id, schedule_id FROM schedule_run "
                + "WHERE status = 'running' AND COALESCE(heartbeat_at, fired_at) < :cut")
                .param("cut", staleBefore)
                .list(com.jujin.freeway.db.Row.class)) {
            var res = db(accountId).query("UPDATE schedule_run SET status = 'interrupted', "
                    + "finished_at = :now, error = COALESCE(error, '心跳超时，判定为中断') "
                    + "WHERE id = :id AND status = 'running'")
                .param("now", System.currentTimeMillis()).param("id", r.string("id"))
                .execute();
            if (res != null && res.rows() > 0) ids.add(r.string("schedule_id"));
        }
        return ids.stream().distinct().toList();
    }

    /** 记录本次运行的两个指纹：结果指纹（排查用）+ 数据指纹（条件/静默判定用）。 */
    public void setFingerprints(String accountId, String scheduleId,
                                String resultHash, String dataSignature) {
        db(accountId).query("UPDATE schedule SET last_result_hash = :h, "
                + "last_data_signature = :sig WHERE id = :id")
            .param("h", resultHash).param("sig", dataSignature).param("id", scheduleId)
            .execute();
    }

    /** 崩溃兜底：把"已认领但没重排"（next_fire_at=0 且未暂停）的任务按 cron 重排。 */
    public int rescheduleOrphans(String accountId, java.util.function.ToLongFunction<String> nextFromCron) {
        int n = 0;
        for (var s : list(accountId)) {
            if (!s.paused() && s.nextFireAt() == 0) {
                long next = nextFromCron.applyAsLong(s.cron());
                if (next > 0) {
                    setPaused(accountId, s.id(), false, next);
                    n++;
                }
            }
        }
        if (n > 0) LOG.info("[schedule] 重排孤儿任务 {} 条（account={}）", n, accountId);
        return n;
    }

    // ── 读 ──────────────────────────────────────────────────

    public List<Schedule> list(String accountId) {
        return db(accountId).query("SELECT * FROM schedule ORDER BY created_at DESC")
            .list(com.jujin.freeway.db.Row.class).stream().map(ScheduleStore::toSchedule).toList();
    }

    public Schedule get(String accountId, String id) {
        return db(accountId).query("SELECT * FROM schedule WHERE id = :id")
            .param("id", id)
            .one(com.jujin.freeway.db.Row.class)
            .map(ScheduleStore::toSchedule).orElse(null);
    }

    /** 到期的任务（未暂停 + next_fire_at <= now 且 > 0）。 */
    public List<Schedule> due(String accountId, long now) {
        return db(accountId).query("SELECT * FROM schedule "
                + "WHERE paused = 0 AND next_fire_at > 0 AND next_fire_at <= :now "
                + "ORDER BY next_fire_at")
            .param("now", now)
            .list(com.jujin.freeway.db.Row.class).stream().map(ScheduleStore::toSchedule).toList();
    }

    public List<Run> runs(String accountId, String scheduleId, int limit) {
        return db(accountId).query("SELECT * FROM schedule_run WHERE schedule_id = :sid "
                + "ORDER BY fired_at DESC LIMIT :limit")
            .param("sid", scheduleId).param("limit", limit)
            .list(com.jujin.freeway.db.Row.class).stream()
            .map(r -> new Run(r.string("id"), r.string("schedule_id"),
                r.longValue("fired_at"), r.longValue("finished_at"),
                r.integer("ok") != null && r.integer("ok") == 1,
                r.string("result_text"), r.string("error"),
                r.string("status"), r.longValue("heartbeat_at"),
                r.integer("silent") != null && r.integer("silent") == 1,
                r.string("skipped_reason")))
            .toList();
    }

    private static Schedule toSchedule(com.jujin.freeway.db.Row r) {
        return new Schedule(r.string("id"), r.string("account_id"), r.string("name"),
            r.string("prompt"), r.string("cron"),
            r.longValue("next_fire_at"), r.integer("paused") != null && r.integer("paused") == 1,
            r.longValue("created_at"), r.longValue("last_fired_at"),
            r.string("last_status"), r.string("last_error"),
            r.string("condition") == null ? "ALWAYS" : r.string("condition"),
            r.integer("silent_when_unchanged") == null || r.integer("silent_when_unchanged") == 1,
            r.string("last_result_hash"), r.string("last_data_signature"));
    }

    /** 供工具/接口用的人读视图。 */
    public Map<String, Object> describe(Schedule s) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", s.id());
        m.put("name", s.name());
        m.put("cron", s.cron());
        m.put("paused", s.paused());
        m.put("prompt", s.prompt());
        m.put("nextFireAt", s.nextFireAt() > 0
            ? Instant.ofEpochMilli(s.nextFireAt()).toString() : null);
        m.put("lastFiredAt", s.lastFiredAt() > 0
            ? Instant.ofEpochMilli(s.lastFiredAt()).toString() : null);
        m.put("lastStatus", s.lastStatus());
        m.put("lastError", s.lastError());
        return m;
    }

    /** cron 下一次触发时间（epoch ms；无法解析返回 0）。 */
    public static long nextFireAt(String cron, long nowMs) {
        long delay = com.jujin.agent.data.cron.CronDelay.msUntilNext(cron, LocalDateTime.now());
        return delay < 0 ? 0 : nowMs + delay;
    }
}
