package com.jujin.agent.scheduler;

import com.jujin.agent.scheduler.rules.SchedulerRules;
import com.jujin.agent.scheduler.port.ScheduleStorePort;
import com.jujin.agent.storage.port.AccountDatabasePort;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.agent.scheduler.port.ScheduleStorePort.Run;
import com.jujin.agent.scheduler.port.ScheduleStorePort.Schedule;
import java.time.Instant;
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
public final class ScheduleStore implements ScheduleStorePort {

    private static final Logger LOG = LoggerFactory.getLogger(ScheduleStore.class);

    /** 兼容旧调用：真正的策略在 engine SchedulerRules。 */
    public static final int MAX_CONSECUTIVE_FAILURES = SchedulerRules.MAX_CONSECUTIVE_FAILURES;
    public static final long BACKOFF_STEP_MS = SchedulerRules.BACKOFF_STEP_MS;
    public static final long MAX_BACKOFF_MS = SchedulerRules.MAX_BACKOFF_MS;

    private final AccountDatabasePort databases;

    @Inject
    public ScheduleStore(AccountDatabasePort databases) {
        this.databases = databases;
    }

    private Database db(String accountId) {
        // 表由 AccountDatabases 打开库时跑迁移建好（db/schema/account/V600__init.sql）
        return databases.forAccount(accountId);
    }

    // ── 写 ──────────────────────────────────────────────────

    /** 新建（id 由调用方给，便于日志/工具返回）。 */
    @Override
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
            .bind("id", id).bind("acc", accountId).bind("name", name)
            .bind("prompt", prompt).bind("cron", cron).bind("next", nextFireAt)
            .bind("now", now)
            .bind("cond", condition == null ? "ALWAYS" : condition)
            .bind("silent", silentWhenUnchanged ? 1 : 0)
            .execute();
        return get(accountId, id);
    }

    /** 暂停/恢复（恢复时由调用方传入新的 nextFireAt）。 */
    @Override
    public boolean setPaused(String accountId, String id, boolean paused, long nextFireAt) {
        // 手动恢复时清零连续失败计数；暂停本身保留计数供界面解释“为什么停了”。
        var r = db(accountId).query("UPDATE schedule SET paused = :p, next_fire_at = :next, "
                + "failure_count = CASE WHEN :p = 0 THEN 0 ELSE failure_count END, "
                + "lease_owner = NULL, lease_expires_at = 0 WHERE id = :id")
            .bind("p", paused ? 1 : 0).bind("next", paused ? 0 : nextFireAt).bind("id", id)
            .execute();
        return r != null && r.rows() > 0;
    }

    @Override
    public boolean delete(String accountId, String id) {
        var r = db(accountId).query("DELETE FROM schedule WHERE id = :id").bind("id", id).execute();
        return r != null && r.rows() > 0;
    }

    /**
     * **认领**一条到期任务：单条 CAS，只有 `next_fire_at` 仍是期望值时才抢到。
     *
     * <p>抢到后置 0（表示"已被认领、尚未重排"）；跑完由 {@link #finish} 写下一个触发时间。
     * 进程中途崩溃留下的 0 由启动时的 {@link #rescheduleOrphans} 兜底。
     */
    @Override
    public boolean claimDue(String accountId, String id, long expectedNextFireAt) {
        return claimDue(accountId, id, expectedNextFireAt, "local", 0);
    }

    /** 认领并写入租约（owner + 过期时间）；多副本只有 CAS 成功者拿到。 */
    public boolean claimDue(String accountId, String id, long expectedNextFireAt,
                            String owner, long leaseTtlMs) {
        long expires = leaseTtlMs > 0 ? System.currentTimeMillis() + leaseTtlMs : 0;
        var r = db(accountId).query("UPDATE schedule SET next_fire_at = 0, "
                + "lease_owner = :owner, lease_expires_at = :expires "
                + "WHERE id = :id AND paused = 0 AND next_fire_at = :expected "
                + "AND (lease_owner IS NULL OR lease_expires_at <= :now)")
            .bind("owner", owner).bind("expires", expires)
            .bind("now", System.currentTimeMillis())
            .bind("id", id).bind("expected", expectedNextFireAt)
            .execute();
        return r != null && r.rows() > 0;
    }

    /** 手动运行认领租约：只占 lease，不动 next_fire_at（保留 cron 排期）。 */
    @Override
    public boolean claimManual(String accountId, String id, String owner, long leaseTtlMs) {
        if (owner == null || owner.isBlank()) return false;
        long now = System.currentTimeMillis();
        long expires = leaseTtlMs > 0 ? now + leaseTtlMs : 0;
        var r = db(accountId).query("UPDATE schedule SET lease_owner = :owner, "
                + "lease_expires_at = :expires WHERE id = :id "
                + "AND (lease_owner IS NULL OR lease_expires_at <= :now)")
            .bind("owner", owner).bind("expires", expires).bind("now", now).bind("id", id)
            .execute();
        return r != null && r.rows() > 0;
    }

    /** 续租；只有当前 owner 仍持有租约时成功（cron 与手动运行都适用）。 */
    public boolean renewLease(String accountId, String id, String owner, long leaseTtlMs) {
        if (leaseTtlMs <= 0) return false;
        return db(accountId).query("UPDATE schedule SET lease_expires_at = :expires "
                + "WHERE id = :id AND lease_owner = :owner")
            .bind("expires", System.currentTimeMillis() + leaseTtlMs)
            .bind("id", id).bind("owner", owner)
            .execute().rows() > 0;
    }

    /** 回收过期租约：按 cron 重排，交给任意副本再次认领。 */
    public int reclaimExpiredLeases(String accountId, long now) {
        int n = 0;
        for (var s : db(accountId).query("SELECT * FROM schedule WHERE next_fire_at = 0 "
                + "AND paused = 0 AND lease_expires_at > 0 AND lease_expires_at <= :now",
                now).list(com.jujin.freeway.db.Row.class).stream()
            .map(ScheduleStore::toSchedule).toList()) {
            long next = nextFireAt(s.cron(), now);
            var r = db(accountId).query("UPDATE schedule SET next_fire_at = :next, "
                    + "lease_owner = NULL, lease_expires_at = 0 "
                    + "WHERE id = :id AND next_fire_at = 0 AND lease_owner IS NOT NULL "
                    + "AND lease_expires_at <= :now")
                .bind("next", next).bind("id", s.id()).bind("now", now)
                .execute();
            if (r != null && r.rows() > 0) n++;
        }
        return n;
    }

    /** 触发结束：记录结果并排下一次。 */
    @Override
    public void finish(String accountId, String id, long nextFireAt, boolean ok, String error) {
        finish(accountId, id, null, nextFireAt, ok, error);
    }

    @Override
    public void finish(String accountId, String id, String owner, long nextFireAt,
                       boolean ok, String error) {
        // Lease owner is part of the write predicate: a worker whose lease expired must
        // never clear or overwrite a newer worker's schedule state.
        // owner==null 只用于旧调用/手动触发：只能匹配当前没有主租约（或本地 legacy owner）
        // 的行，绝不能当通配符覆盖另一个副本正在持有的租约。
        String ownerPredicate = owner == null
            ? " AND (lease_owner IS NULL OR lease_owner = 'local')"
            : " AND lease_owner = :owner";
        var q = db(accountId).query("UPDATE schedule SET "
                + "failure_count = CASE WHEN :ok = 1 THEN 0 ELSE failure_count + 1 END, "
                + "paused = CASE WHEN :ok = 1 THEN paused "
                + "              WHEN failure_count + 1 >= :max THEN 1 ELSE paused END, "
                + "next_fire_at = CASE WHEN :ok = 1 THEN :next "
                + "                    WHEN failure_count + 1 >= :max THEN 0 ELSE :next END, "
                + "last_fired_at = :now, last_status = :status, last_error = :err, "
                + "lease_owner = NULL, lease_expires_at = 0 WHERE id = :id" + ownerPredicate)
            .bind("ok", ok ? 1 : 0)
            .bind("max", MAX_CONSECUTIVE_FAILURES)
            .bind("next", nextFireAt)
            .bind("now", System.currentTimeMillis())
            .bind("status", ok ? "ok" : "failed")
            .bind("err", error)
            .bind("id", id);
        if (owner != null) q.bind("owner", owner);
        q.execute();
    }

    @Override
    public void finishManual(String accountId, String id, String owner, boolean ok, String error) {
        if (owner == null || owner.isBlank()) return;
        db(accountId).query("UPDATE schedule SET last_fired_at = :now, last_status = :status, "
                + "last_error = :err, lease_owner = NULL, lease_expires_at = 0 "
                + "WHERE id = :id AND lease_owner = :owner")
            .bind("now", System.currentTimeMillis())
            .bind("status", ok ? "ok" : "failed")
            .bind("err", error)
            .bind("id", id).bind("owner", owner)
            .execute();
    }

    /** 兼容旧调用：真正的策略在 engine SchedulerRules。 */
    public static long retryAt(int failureCount, long nowMs) {
        return SchedulerRules.retryAt(failureCount, nowMs);
    }

    @Override
    public void recordRun(String accountId, Run run) {
        db(accountId).query("INSERT INTO schedule_run "
                + "(id, schedule_id, fired_at, finished_at, ok, result_text, error, "
                + " status, heartbeat_at, silent, skipped_reason) "
                + "VALUES (:id, :sid, :fired, :fin, :ok, :text, :err, :status, :hb, :silent, :skip)")
            .bind("id", run.id()).bind("sid", run.scheduleId())
            .bind("fired", run.firedAt()).bind("fin", run.finishedAt())
            .bind("ok", run.ok() ? 1 : 0).bind("text", run.resultText())
            .bind("err", run.error())
            .bind("status", run.status()).bind("hb", run.heartbeatAt())
            .bind("silent", run.silent() ? 1 : 0).bind("skip", run.skippedReason())
            .execute();
    }

    /**
     * **开始一次运行**（先落 running 行，再干活）。
     *
     * <p>为什么先写行再跑：崩溃时库里留下 `running` + 心跳，才能被扫出来判为 interrupted。
     * "跑完才写记录"在崩溃时就什么都没留下 —— 用户以为今天没触发。
     */
    @Override
    public void beginRun(String accountId, String runId, String scheduleId, long firedAt) {
        db(accountId).query("INSERT INTO schedule_run "
                + "(id, schedule_id, fired_at, finished_at, ok, status, heartbeat_at) "
                + "VALUES (:id, :sid, :fired, 0, 0, 'running', :hb)")
            .bind("id", runId).bind("sid", scheduleId)
            .bind("fired", firedAt).bind("hb", firedAt)
            .execute();
    }

    /** 运行期心跳续期（僵尸判定靠它，而不是靠"跑了多久"—— 长任务也可能健康）。 */
    @Override
    public void heartbeat(String accountId, String runId) {
        db(accountId).query("UPDATE schedule_run SET heartbeat_at = :hb "
                + "WHERE id = :id AND status = 'running'")
            .bind("hb", System.currentTimeMillis()).bind("id", runId)
            .execute();
    }

    /** 一次运行收口（status: ok / failed / skipped / interrupted）。 */
    @Override
    public void closeRun(String accountId, String runId, String status, boolean ok,
                         String text, String error, boolean silent, String skippedReason) {
        db(accountId).query("UPDATE schedule_run SET finished_at = :fin, status = :status, "
                + "ok = :ok, result_text = :text, error = :err, silent = :silent, "
                + "skipped_reason = :skip WHERE id = :id")
            .bind("fin", System.currentTimeMillis())
            .bind("status", status).bind("ok", ok ? 1 : 0)
            .bind("text", text).bind("err", error)
            .bind("silent", silent ? 1 : 0).bind("skip", skippedReason)
            .bind("id", runId)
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
    @Override
    public List<String> reclaimZombieRuns(String accountId, long staleBefore) {
        var ids = new java.util.ArrayList<String>();
        for (var r : db(accountId).query("SELECT id, schedule_id FROM schedule_run "
                + "WHERE status = 'running' AND COALESCE(heartbeat_at, fired_at) < :cut")
                .bind("cut", staleBefore)
                .list(com.jujin.freeway.db.Row.class)) {
            var res = db(accountId).query("UPDATE schedule_run SET status = 'interrupted', "
                    + "finished_at = :now, error = COALESCE(error, '心跳超时，判定为中断') "
                    + "WHERE id = :id AND status = 'running'")
                .bind("now", System.currentTimeMillis()).bind("id", r.asString("id"))
                .execute();
            if (res != null && res.rows() > 0) ids.add(r.asString("schedule_id"));
        }
        return ids.stream().distinct().toList();
    }

    /** 记录本次运行的两个指纹：结果指纹（排查用）+ 数据指纹（条件/静默判定用）。 */
    @Override
    public void setFingerprints(String accountId, String scheduleId,
                                String resultHash, String dataSignature) {
        db(accountId).query("UPDATE schedule SET last_result_hash = :h, "
                + "last_data_signature = :sig WHERE id = :id")
            .bind("h", resultHash).bind("sig", dataSignature).bind("id", scheduleId)
            .execute();
    }

    /** 崩溃兜底：把"已认领但没重排"（next_fire_at=0 且未暂停）的任务按 cron 重排。 */
    @Override
    public int rescheduleOrphans(String accountId, java.util.function.ToLongFunction<String> nextFromCron) {
        int n = 0;
        long now = System.currentTimeMillis();
        for (var s : list(accountId)) {
            if (!s.paused() && s.nextFireAt() == 0) {
                var lease = db(accountId).query("SELECT lease_owner, lease_expires_at FROM schedule "
                        + "WHERE id = :id", s.id()).one(com.jujin.freeway.db.Row.class).orElse(null);
                if (lease != null && lease.asString("lease_owner") != null
                        && lease.asLong("lease_expires_at") > now) {
                    continue; // 别的副本正在跑
                }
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

    @Override
    public List<Schedule> list(String accountId) {
        return db(accountId).query("SELECT * FROM schedule ORDER BY created_at DESC")
            .list(com.jujin.freeway.db.Row.class).stream().map(ScheduleStore::toSchedule).toList();
    }

    @Override
    public Schedule get(String accountId, String id) {
        return db(accountId).query("SELECT * FROM schedule WHERE id = :id")
            .bind("id", id)
            .one(com.jujin.freeway.db.Row.class)
            .map(ScheduleStore::toSchedule).orElse(null);
    }

    /** 到期的任务（未暂停 + next_fire_at <= now 且 > 0）。 */
    @Override
    public List<Schedule> due(String accountId, long now) {
        return db(accountId).query("SELECT * FROM schedule "
                + "WHERE paused = 0 AND next_fire_at > 0 AND next_fire_at <= :now "
                + "ORDER BY next_fire_at")
            .bind("now", now)
            .list(com.jujin.freeway.db.Row.class).stream().map(ScheduleStore::toSchedule).toList();
    }

    @Override
    public List<Run> runs(String accountId, String scheduleId, int limit) {
        return db(accountId).query("SELECT * FROM schedule_run WHERE schedule_id = :sid "
                + "ORDER BY fired_at DESC LIMIT :limit")
            .bind("sid", scheduleId).bind("limit", limit)
            .list(com.jujin.freeway.db.Row.class).stream()
            .map(r -> new Run(r.asString("id"), r.asString("schedule_id"),
                r.asLong("fired_at"), r.asLong("finished_at"),
                r.asInt("ok") != null && r.asInt("ok") == 1,
                r.asString("result_text"), r.asString("error"),
                r.asString("status"), r.asLong("heartbeat_at"),
                r.asInt("silent") != null && r.asInt("silent") == 1,
                r.asString("skipped_reason")))
            .toList();
    }

    private static Schedule toSchedule(com.jujin.freeway.db.Row r) {
        return new Schedule(r.asString("id"), r.asString("account_id"), r.asString("name"),
            r.asString("prompt"), r.asString("cron"),
            r.asLong("next_fire_at"), r.asInt("paused") != null && r.asInt("paused") == 1,
            r.asLong("created_at"), r.asLong("last_fired_at"),
            r.asString("last_status"), r.asString("last_error"),
            r.asString("condition") == null ? "ALWAYS" : r.asString("condition"),
            r.asInt("silent_when_unchanged") == null || r.asInt("silent_when_unchanged") == 1,
            r.asString("last_result_hash"), r.asString("last_data_signature"),
            r.asInt("failure_count") == null ? 0 : r.asInt("failure_count"));
    }

    /** 供工具/接口用的人读视图。 */
    @Override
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
        m.put("failureCount", s.failureCount());
        m.put("autoDisabled", s.paused() && s.failureCount() >= MAX_CONSECUTIVE_FAILURES);
        return m;
    }

    /** 兼容旧调用：真正的策略在 engine SchedulerRules。 */
    public static long nextFireAt(String cron, long nowMs) {
        return SchedulerRules.nextFireAt(cron, nowMs);
    }
}
