package com.jujin.agent.cloud.store.job;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.runtime.run.RunHandle;
import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunLease;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 长任务 run 的 PostgreSQL 账本：多副本共享状态，查询/取消不再落到提交副本的内存。 */
public final class PostgresRunStore implements RunStore {

    private final Database db;
    private final Clock clock;

    @Inject
    public PostgresRunStore(CloudDatabase database) {
        this(database, Clock.systemUTC());
    }

    PostgresRunStore(CloudDatabase database, Clock clock) {
        this.db = database.db();
        this.clock = clock;
    }

    @Override
    public RunHandle create(String kind, String accountId, String title) {
        var id = RunId.generate(clock);
        long now = System.currentTimeMillis();
        db.execute("INSERT INTO cloud_run(run_id, account_id, kind, title, status, created_at, steps_done) "
                + "VALUES (?, ?, ?, ?, ?, ?, 0)",
            id.value(), accountId == null ? "" : accountId, kind, title,
            RunStatus.QUEUED.name(), now);
        return new RunHandle(id, kind, accountId, title, RunStatus.QUEUED,
            Instant.ofEpochMilli(now), null, null, null, 0, null, null);
    }

    @Override
    public void markRunning(RunId id) {
        var h = require(id);
        if (h.status() == RunStatus.RUNNING) return;
        if (h.status() != RunStatus.QUEUED) {
            throw new IllegalStateException("run " + id + " 处于 " + h.status() + "，不能再进入 RUNNING");
        }
        int rows = db.execute("UPDATE cloud_run SET status = ?, started_at = ? "
                + "WHERE run_id = ? AND status = ?",
            RunStatus.RUNNING.name(), System.currentTimeMillis(), id.value(), RunStatus.QUEUED.name()).rows();
        if (rows == 0) {
            throw new IllegalStateException("run " + id + " 状态已被并发修改，不能进入 RUNNING");
        }
    }

    @Override
    public void progress(RunId id, String step, int stepsDone) {
        db.execute("UPDATE cloud_run SET current_step = ?, steps_done = GREATEST(steps_done, ?) "
                + "WHERE run_id = ? AND status IN (?, ?)",
            step, Math.max(0, stepsDone), id.value(),
            RunStatus.QUEUED.name(), RunStatus.RUNNING.name());
    }

    @Override
    public void finish(RunId id, RunStatus status, String summary, String error) {
        validateFinish(id, status, error);
        var h = require(id);
        if (!h.status().canMoveTo(status)) {
            throw new IllegalStateException("run " + id + " 已经是 " + h.status() + "，不能再改成 " + status);
        }
        long now = System.currentTimeMillis();
        int rows = db.execute("UPDATE cloud_run SET status = ?, finished_at = ?, summary = ?, error = ?, "
                + "started_at = COALESCE(started_at, ?) WHERE run_id = ? AND status = ?",
            status.name(), now, summary, error, now, id.value(), h.status().name()).rows();
        if (rows == 0) {
            throw new IllegalStateException("run " + id + " 状态已被并发修改");
        }
    }

    /**
     * 条件终态写：终态迁移条件与队列租约所有权在同一个 SQL 里原子校验。
     * 队列进入重领/失租后，旧执行的 UPDATE 影响 0 行，返回 false，不覆盖终态。
     */
    @Override
    public boolean finishGuarded(RunId id, RunStatus status, String summary, String error,
                                 RunLease lease) {
        validateFinish(id, status, error);
        if (lease == null) return false;
        long now = System.currentTimeMillis();
        int rows = db.execute("UPDATE cloud_run SET status = ?, finished_at = ?, summary = ?, "
                + "error = ?, started_at = COALESCE(started_at, ?) "
                + "WHERE run_id = ? AND status IN (?, ?) "
                + "AND EXISTS (SELECT 1 FROM cloud_run_job j "
                + "WHERE j.run_id = cloud_run.run_id AND j.state = 'LEASED' "
                + "AND j.lease_owner = ? AND j.attempts = ? AND j.lease_until > ?)",
            status.name(), now, summary, error, now, id.value(),
            RunStatus.QUEUED.name(), RunStatus.RUNNING.name(),
            lease.ownerId(), lease.attempt(), now).rows();
        return rows == 1;
    }

    private static void validateFinish(RunId id, RunStatus status, String error) {
        if (status == null || !status.terminal()) {
            throw new IllegalArgumentException("finish 只接受终态，收到 " + status);
        }
        if (status == RunStatus.FAILED && (error == null || error.isBlank())) {
            throw new IllegalArgumentException("FAILED 必须带 error（run " + id + "）");
        }
    }

    @Override
    public Optional<RunHandle> get(RunId id) {
        return db.query("SELECT * FROM cloud_run WHERE run_id = ?", id.value())
            .one(Row.class).map(PostgresRunStore::toHandle);
    }

    @Override
    public List<RunHandle> recent(String accountId, int limit) {
        var out = new ArrayList<RunHandle>();
        for (Row row : db.query("SELECT * FROM cloud_run WHERE account_id = ? "
                + "ORDER BY created_at DESC LIMIT ?",
                accountId == null ? "" : accountId, Math.max(1, limit)).list(Row.class)) {
            out.add(toHandle(row));
        }
        return List.copyOf(out);
    }

    @Override
    public List<RunHandle> nonTerminal() {
        var out = new ArrayList<RunHandle>();
        for (Row row : db.query("SELECT * FROM cloud_run WHERE status IN (?, ?)",
                RunStatus.QUEUED.name(), RunStatus.RUNNING.name()).list(Row.class)) {
            out.add(toHandle(row));
        }
        return List.copyOf(out);
    }

    @Override
    public boolean cancel(RunId id, String reason) {
        long now = System.currentTimeMillis();
        return db.execute("UPDATE cloud_run SET status = ?, finished_at = ?, error = ? "
                + "WHERE run_id = ? AND status IN (?, ?)",
            RunStatus.CANCELLED.name(), now,
            reason == null || reason.isBlank() ? "已取消：用户或策略主动停止" : reason,
            id.value(), RunStatus.QUEUED.name(), RunStatus.RUNNING.name()).rows() > 0;
    }

    @Override
    public int interruptLeftovers(String reason) {
        long now = System.currentTimeMillis();
        return db.execute("UPDATE cloud_run SET status = ?, finished_at = ?, error = ? "
                + "WHERE status IN (?, ?)",
            RunStatus.INTERRUPTED.name(), now,
            reason == null || reason.isBlank() ? "进程在本次 run 结束前退出（重启/崩溃），已标记为中断" : reason,
            RunStatus.QUEUED.name(), RunStatus.RUNNING.name()).rows();
    }

    @Override
    public Instant now() {
        return Instant.now(clock);
    }

    private RunHandle require(RunId id) {
        return get(id).orElseThrow(() -> new IllegalStateException("没有这个 run：" + id));
    }

    private static RunHandle toHandle(Row row) {
        return new RunHandle(
            RunId.of(row.asString("run_id")),
            row.asString("kind"),
            row.asString("account_id"),
            row.asString("title"),
            RunStatus.valueOf(row.asString("status")),
            Instant.ofEpochMilli(row.asLong("created_at")),
            instant(row.asLong("started_at")),
            instant(row.asLong("finished_at")),
            row.asString("current_step"),
            row.asLong("steps_done") == null ? 0 : row.asLong("steps_done").intValue(),
            row.asString("summary"),
            row.asString("error"));
    }

    private static Instant instant(Long millis) {
        return millis == null ? null : Instant.ofEpochMilli(millis);
    }
}
