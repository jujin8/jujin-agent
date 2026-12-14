package com.jujin.agent.cloud.store.scheduler;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.scheduler.port.SchedulerJobPort;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 基础设施任务的 PostgreSQL 任务锁 + run 账本。
 *
 * <p>执行前用一条 upsert 抢锁（过期锁可被接管）；抢到后才写 RUNNING run。
 * 旧副本崩溃留下的 RUNNING 行在接管时标成 INTERRUPTED —— "进程死了"不能
 * 一直显示成运行中。finish 只更新自己那条仍为 RUNNING 的记录，不会覆盖
 * 已被接管方标成 INTERRUPTED 的状态。
 */
public final class PostgresSchedulerJobs implements SchedulerJobPort {

    private final Database db;

    @Inject
    public PostgresSchedulerJobs(CloudDatabase database) {
        this.db = database.db();
    }

    @Override
    public boolean tryStart(String job, String runId, String owner, long ttlMs) {
        long now = System.currentTimeMillis();
        long expires = now + Math.max(1, ttlMs);
        var acquired = new java.util.concurrent.atomic.AtomicBoolean(false);
        // 抢锁 + 标记旧 run INTERRUPTED + 写新 RUNNING 必须同一事务：
        // 进程死在中间会留下“锁已换 owner 但旧 run 仍 RUNNING / 新 run 不存在”的不一致观测。
        db.transaction(() -> {
            boolean got = db.query(
                    "INSERT INTO cloud_scheduler_job_lock(job, owner, run_id, expires_at) "
                        + "VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT (job) DO UPDATE SET owner = EXCLUDED.owner, "
                        + "run_id = EXCLUDED.run_id, expires_at = EXCLUDED.expires_at "
                        + "WHERE cloud_scheduler_job_lock.expires_at <= ? RETURNING job",
                    job, owner, runId, expires, now).one(String.class).isPresent();
            if (!got) return;
            db.execute("UPDATE cloud_scheduler_run SET status = 'INTERRUPTED', finished_at = ?, "
                    + "error = ? WHERE job = ? AND status = 'RUNNING'",
                now, "previous run lost its job lock", job);
            db.execute("INSERT INTO cloud_scheduler_run(job, run_id, owner, started_at, status) "
                + "VALUES (?, ?, ?, ?, 'RUNNING')", job, runId, owner, now);
            acquired.set(true);
        });
        return acquired.get();
    }

    @Override
    public boolean renew(String job, String owner, long ttlMs) {
        long now = System.currentTimeMillis();
        return db.execute("UPDATE cloud_scheduler_job_lock SET expires_at = ? "
                + "WHERE job = ? AND owner = ? AND expires_at > ?",
            now + Math.max(1, ttlMs), job, owner, now).rows() > 0;
    }

    @Override
    public void finish(String job, String runId, String owner, String status, String error) {
        long now = System.currentTimeMillis();
        // 收尾与放锁同一事务：避免“run 已终态但锁还占着”让下一轮白等 TTL。
        db.transaction(() -> {
            db.execute("UPDATE cloud_scheduler_run SET finished_at = ?, status = ?, error = ? "
                    + "WHERE job = ? AND run_id = ? AND owner = ? AND status = 'RUNNING'",
                now, status, error, job, runId, owner);
            db.execute("DELETE FROM cloud_scheduler_job_lock "
                + "WHERE job = ? AND owner = ? AND run_id = ?", job, owner, runId);
        });
    }

    @Override
    public Optional<Run> latest(String job) {
        return db.query("SELECT * FROM cloud_scheduler_run WHERE job = ? "
                + "ORDER BY started_at DESC LIMIT 1", job)
            .one(Row.class).map(PostgresSchedulerJobs::toRun);
    }

    @Override
    public List<Run> recent(int limit) {
        var out = new ArrayList<Run>();
        for (Row row : db.query("SELECT * FROM cloud_scheduler_run "
                + "ORDER BY started_at DESC LIMIT ?", Math.max(0, limit)).list(Row.class)) {
            out.add(toRun(row));
        }
        return out;
    }

    private static Run toRun(Row row) {
        return new Run(row.asString("job"), row.asString("run_id"), row.asString("owner"),
            row.asLong("started_at"), row.asLong("finished_at"),
            row.asString("status"), row.asString("error"));
    }
}
