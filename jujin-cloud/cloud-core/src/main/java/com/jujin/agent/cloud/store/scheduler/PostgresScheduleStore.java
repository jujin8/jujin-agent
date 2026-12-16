package com.jujin.agent.cloud.store.scheduler;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.scheduler.rules.SchedulerRules;
import com.jujin.agent.scheduler.port.ScheduleStorePort;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 用户定时任务的 Postgres 实现；account_id 是每张表的主键前缀。 */
public final class PostgresScheduleStore implements ScheduleStorePort {

    private final Database db;

    public PostgresScheduleStore(CloudDatabase database) {
        this.db = database.db();
    }

    @Override
    public ScheduleStorePort.Schedule create(String accountId, String id, String name, String prompt,
                                         String cron, long nextFireAt) {
        return create(accountId, id, name, prompt, cron, nextFireAt, "ALWAYS", true);
    }

    @Override
    public ScheduleStorePort.Schedule create(String accountId, String id, String name, String prompt,
                                         String cron, long nextFireAt, String condition,
                                         boolean silentWhenUnchanged) {
        db.execute("INSERT INTO cloud_schedule(account_id, id, name, prompt, cron, next_fire_at, "
                + "paused, created_at, condition, silent_when_unchanged) "
                + "VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?)",
            accountId, id, name, prompt, cron, nextFireAt, System.currentTimeMillis(),
            condition == null ? "ALWAYS" : condition, silentWhenUnchanged ? 1 : 0);
        return get(accountId, id);
    }

    @Override
    public boolean setPaused(String accountId, String id, boolean paused, long nextFireAt) {
        return db.execute("UPDATE cloud_schedule SET paused = ?, next_fire_at = ?, "
                + "failure_count = CASE WHEN ? = 0 THEN 0 ELSE failure_count END, "
                + "lease_owner = NULL, lease_expires_at = 0 "
                + "WHERE account_id = ? AND id = ?",
            paused ? 1 : 0, paused ? 0 : nextFireAt, paused ? 1 : 0,
            accountId, id).rows() > 0;
    }

    @Override
    public boolean delete(String accountId, String id) {
        return db.execute("DELETE FROM cloud_schedule WHERE account_id = ? AND id = ?",
            accountId, id).rows() > 0;
    }

    @Override
    public boolean claimDue(String accountId, String id, long expectedNextFireAt) {
        return claimDue(accountId, id, expectedNextFireAt, "local", 0);
    }

    @Override
    public boolean claimDue(String accountId, String id, long expectedNextFireAt,
                            String owner, long leaseTtlMs) {
        long expires = leaseTtlMs > 0 ? System.currentTimeMillis() + leaseTtlMs : 0;
        return db.execute("UPDATE cloud_schedule SET next_fire_at = 0, lease_owner = ?, "
                + "lease_expires_at = ? WHERE account_id = ? AND id = ? AND paused = 0 "
                + "AND next_fire_at = ? AND (lease_owner IS NULL OR lease_expires_at <= ?)",
            owner, expires, accountId, id, expectedNextFireAt, System.currentTimeMillis()).rows() > 0;
    }

    @Override
    public boolean claimManual(String accountId, String id, String owner, long leaseTtlMs) {
        if (owner == null || owner.isBlank()) return false;
        long now = System.currentTimeMillis();
        long expires = leaseTtlMs > 0 ? now + leaseTtlMs : 0;
        return db.execute("UPDATE cloud_schedule SET lease_owner = ?, lease_expires_at = ? "
                + "WHERE account_id = ? AND id = ? "
                + "AND (lease_owner IS NULL OR lease_expires_at <= ?)",
            owner, expires, accountId, id, now).rows() > 0;
    }

    @Override
    public boolean renewLease(String accountId, String id, String owner, long leaseTtlMs) {
        if (leaseTtlMs <= 0) return false;
        return db.execute("UPDATE cloud_schedule SET lease_expires_at = ? WHERE account_id = ? "
                + "AND id = ? AND lease_owner = ?",
            System.currentTimeMillis() + leaseTtlMs, accountId, id, owner).rows() > 0;
    }

    @Override
    public int reclaimExpiredLeases(String accountId, long now) {
        int n = 0;
        for (Row r : db.query("SELECT * FROM cloud_schedule WHERE account_id = ? "
                + "AND next_fire_at = 0 AND paused = 0 AND lease_expires_at > 0 "
                + "AND lease_expires_at <= ?", accountId, now).list(Row.class)) {
            var s = toSchedule(r);
            long next = SchedulerRules.nextFireAt(s.cron(), now);
            int rows = db.execute("UPDATE cloud_schedule SET next_fire_at = ?, lease_owner = NULL, "
                    + "lease_expires_at = 0 WHERE account_id = ? AND id = ? AND next_fire_at = 0 "
                    + "AND lease_owner IS NOT NULL AND lease_expires_at <= ?",
                next, accountId, s.id(), now).rows();
            if (rows > 0) n++;
        }
        return n;
    }

    @Override
    public void finish(String accountId, String id, long nextFireAt, boolean ok, String error) {
        finish(accountId, id, null, nextFireAt, ok, error);
    }

    @Override
    public void finish(String accountId, String id, String owner, long nextFireAt,
                       boolean ok, String error) {
        String ownerPredicate = owner == null
            ? " AND (lease_owner IS NULL OR lease_owner = 'local')"
            : " AND lease_owner = ?";
        var args = new ArrayList<Object>();
        args.add(ok ? 1 : 0);
        args.add(ok ? 1 : 0);
        args.add(SchedulerRules.MAX_CONSECUTIVE_FAILURES);
        args.add(ok ? 1 : 0);
        args.add(nextFireAt);
        args.add(SchedulerRules.MAX_CONSECUTIVE_FAILURES);
        args.add(nextFireAt);
        args.add(System.currentTimeMillis());
        args.add(ok ? "ok" : "failed");
        args.add(error);
        args.add(accountId);
        args.add(id);
        if (owner != null) args.add(owner);
        db.execute("UPDATE cloud_schedule SET "
                + "failure_count = CASE WHEN ? = 1 THEN 0 ELSE failure_count + 1 END, "
                + "paused = CASE WHEN ? = 1 THEN paused "
                + "              WHEN failure_count + 1 >= ? THEN 1 ELSE paused END, "
                + "next_fire_at = CASE WHEN ? = 1 THEN ? "
                + "                    WHEN failure_count + 1 >= ? THEN 0 ELSE ? END, "
                + "last_fired_at = ?, last_status = ?, last_error = ?, "
                + "lease_owner = NULL, lease_expires_at = 0 "
                + "WHERE account_id = ? AND id = ?" + ownerPredicate,
            args.toArray());
    }

    @Override
    public void finishManual(String accountId, String id, String owner, boolean ok, String error) {
        if (owner == null || owner.isBlank()) return;
        db.execute("UPDATE cloud_schedule SET last_fired_at = ?, last_status = ?, "
                + "last_error = ?, lease_owner = NULL, lease_expires_at = 0 "
                + "WHERE account_id = ? AND id = ? AND lease_owner = ?",
            System.currentTimeMillis(), ok ? "ok" : "failed", error, accountId, id, owner);
    }

    @Override
    public void recordRun(String accountId, ScheduleStorePort.Run run) {
        db.execute("INSERT INTO cloud_schedule_run(id, account_id, schedule_id, fired_at, "
                + "finished_at, ok, result_text, error, status, heartbeat_at, silent, skipped_reason) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            run.id(), accountId, run.scheduleId(), run.firedAt(), run.finishedAt(),
            run.ok() ? 1 : 0, run.resultText(), run.error(), run.status(), run.heartbeatAt(),
            run.silent() ? 1 : 0, run.skippedReason());
    }

    @Override
    public void beginRun(String accountId, String runId, String scheduleId, long firedAt) {
        db.execute("INSERT INTO cloud_schedule_run(id, account_id, schedule_id, fired_at, "
                + "finished_at, ok, status, heartbeat_at) "
                + "VALUES (?, ?, ?, ?, 0, 0, 'running', ?)",
            runId, accountId, scheduleId, firedAt, firedAt);
    }

    @Override
    public void heartbeat(String accountId, String runId) {
        db.execute("UPDATE cloud_schedule_run SET heartbeat_at = ? "
                + "WHERE account_id = ? AND id = ? AND status = 'running'",
            System.currentTimeMillis(), accountId, runId);
    }

    @Override
    public void closeRun(String accountId, String runId, String status, boolean ok,
                         String text, String error, boolean silent, String skippedReason) {
        db.execute("UPDATE cloud_schedule_run SET finished_at = ?, status = ?, ok = ?, "
                + "result_text = ?, error = ?, silent = ?, skipped_reason = ? "
                + "WHERE account_id = ? AND id = ?",
            System.currentTimeMillis(), status, ok ? 1 : 0, text, error, silent ? 1 : 0,
            skippedReason, accountId, runId);
    }

    @Override
    public List<String> reclaimZombieRuns(String accountId, long staleBefore) {
        var ids = new ArrayList<String>();
        for (Row r : db.query("SELECT id, schedule_id FROM cloud_schedule_run "
                + "WHERE account_id = ? AND status = 'running' "
                + "AND COALESCE(heartbeat_at, fired_at) < ?", accountId, staleBefore).list(Row.class)) {
            int rows = db.execute("UPDATE cloud_schedule_run SET status = 'interrupted', "
                    + "finished_at = ?, error = COALESCE(error, '心跳超时，判定为中断') "
                    + "WHERE account_id = ? AND id = ? AND status = 'running'",
                System.currentTimeMillis(), accountId, r.asString("id")).rows();
            if (rows > 0) ids.add(r.asString("schedule_id"));
        }
        return ids.stream().distinct().toList();
    }

    @Override
    public void setFingerprints(String accountId, String scheduleId, String resultHash,
                                String dataSignature) {
        db.execute("UPDATE cloud_schedule SET last_result_hash = ?, last_data_signature = ? "
                + "WHERE account_id = ? AND id = ?", resultHash, dataSignature, accountId, scheduleId);
    }

    @Override
    public int rescheduleOrphans(String accountId, java.util.function.ToLongFunction<String> nextFromCron) {
        int n = 0;
        long now = System.currentTimeMillis();
        for (var s : list(accountId)) {
            if (!s.paused() && s.nextFireAt() == 0) {
                var lease = db.query("SELECT lease_owner, lease_expires_at FROM cloud_schedule "
                        + "WHERE account_id = ? AND id = ?", accountId, s.id())
                    .one(Row.class).orElse(null);
                if (lease != null && lease.asString("lease_owner") != null
                        && lease.asLong("lease_expires_at") > now) {
                    continue;
                }
                long next = nextFromCron.applyAsLong(s.cron());
                if (next > 0) {
                    setPaused(accountId, s.id(), false, next);
                    n++;
                }
            }
        }
        return n;
    }

    @Override
    public List<ScheduleStorePort.Schedule> list(String accountId) {
        return db.query("SELECT * FROM cloud_schedule WHERE account_id = ? ORDER BY created_at DESC",
                accountId).list(Row.class).stream().map(PostgresScheduleStore::toSchedule).toList();
    }

    @Override
    public ScheduleStorePort.Schedule get(String accountId, String id) {
        return db.query("SELECT * FROM cloud_schedule WHERE account_id = ? AND id = ?",
                accountId, id).one(Row.class).map(PostgresScheduleStore::toSchedule).orElse(null);
    }

    @Override
    public List<ScheduleStorePort.Schedule> due(String accountId, long now) {
        return db.query("SELECT * FROM cloud_schedule WHERE account_id = ? AND paused = 0 "
                + "AND next_fire_at > 0 AND next_fire_at <= ? ORDER BY next_fire_at",
                accountId, now).list(Row.class).stream().map(PostgresScheduleStore::toSchedule).toList();
    }

    @Override
    public List<ScheduleStorePort.Run> runs(String accountId, String scheduleId, int limit) {
        return db.query("SELECT * FROM cloud_schedule_run WHERE account_id = ? AND schedule_id = ? "
                + "ORDER BY fired_at DESC LIMIT ?", accountId, scheduleId, limit)
            .list(Row.class).stream().map(r -> new ScheduleStorePort.Run(
                r.asString("id"), r.asString("schedule_id"), r.asLong("fired_at"),
                r.asLong("finished_at"), r.asInt("ok") != null && r.asInt("ok") == 1,
                r.asString("result_text"), r.asString("error"), r.asString("status"),
                r.asLong("heartbeat_at"), r.asInt("silent") != null && r.asInt("silent") == 1,
                r.asString("skipped_reason"))).toList();
    }

    @Override
    public Map<String, Object> describe(ScheduleStorePort.Schedule s) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", s.id());
        m.put("name", s.name());
        m.put("cron", s.cron());
        m.put("paused", s.paused());
        m.put("prompt", s.prompt());
        m.put("nextFireAt", s.nextFireAt() > 0 ? Instant.ofEpochMilli(s.nextFireAt()).toString() : null);
        m.put("lastFiredAt", s.lastFiredAt() > 0 ? Instant.ofEpochMilli(s.lastFiredAt()).toString() : null);
        m.put("lastStatus", s.lastStatus());
        m.put("lastError", s.lastError());
        m.put("failureCount", s.failureCount());
        m.put("autoDisabled", s.paused()
            && s.failureCount() >= SchedulerRules.MAX_CONSECUTIVE_FAILURES);
        return m;
    }

    private static ScheduleStorePort.Schedule toSchedule(Row r) {
        return new ScheduleStorePort.Schedule(r.asString("id"), r.asString("account_id"), r.asString("name"),
            r.asString("prompt"), r.asString("cron"), r.asLong("next_fire_at"),
            r.asInt("paused") != null && r.asInt("paused") == 1,
            r.asLong("created_at"), r.asLong("last_fired_at"),
            r.asString("last_status"), r.asString("last_error"),
            r.asString("condition") == null ? "ALWAYS" : r.asString("condition"),
            r.asInt("silent_when_unchanged") == null || r.asInt("silent_when_unchanged") == 1,
            r.asString("last_result_hash"), r.asString("last_data_signature"),
            r.asInt("failure_count") == null ? 0 : r.asInt("failure_count"));
    }
}
