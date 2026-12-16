package com.jujin.agent.cloud.store.job;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.agent.runtime.run.RunLease;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Postgres durable run queue。
 *
 * <p>API 只负责 {@link #enqueue(Job)}；Worker 用一条 {@code FOR UPDATE SKIP LOCKED}
 * 的原子 UPDATE 领取任务。租约过期/Worker 崩溃后，任务可被另一个副本重新领取。
 * 队列只保存可重建执行所需的最小 payload，run 的可观察状态仍在 {@code cloud_run}。
 */
public final class PostgresRunJobQueue implements RunJobDispatch {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(PostgresRunJobQueue.class);
    private static final String PENDING = "PENDING";
    private static final String LEASED = "LEASED";
    private static final String DONE = "DONE";
    private static final String FAILED = "FAILED";
    private static final String CANCELLED = "CANCELLED";

    private final Database db;

    @Inject
    public PostgresRunJobQueue(CloudDatabase database) {
        this.db = database.db();
    }

    @Override
    public boolean enqueue(Job job) {
        long now = System.currentTimeMillis();
        db.execute("INSERT INTO cloud_run_job(run_id, kind, account_id, payload, state, attempts, "
                + "available_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 0, ?, ?, ?)",
            job.runId().value(), job.kind(), job.accountId(), JsonUtils.toJson(job.payload()),
            PENDING, now, now, now);
        return true;
    }

    /**
     * 领取一条可执行任务。UPDATE 与候选 SELECT 在同一个语句里，依赖 PostgreSQL
     * {@code SKIP LOCKED} 做多 Worker 无锁竞争。
     */
    public Optional<Claimed> claim(String workerId, String kind, Duration lease) {
        return claim(workerId, java.util.Set.of(kind), lease);
    }

    public Optional<Claimed> claim(String workerId, java.util.Set<String> kinds, Duration lease) {
        if (kinds == null || kinds.isEmpty()) return Optional.empty();
        long now = System.currentTimeMillis();
        long leaseUntil = now + Math.max(1_000, lease.toMillis());
        String placeholders = String.join(", ", java.util.Collections.nCopies(kinds.size(), "?"));
        var args = new java.util.ArrayList<Object>();
        args.addAll(kinds);
        args.add(PENDING);
        args.add(now);
        args.add(LEASED);
        args.add(now);
        args.add(LEASED);
        args.add(workerId);
        args.add(leaseUntil);
        args.add(now);
        String sql = """
                WITH candidate AS (
                    SELECT run_id
                      FROM cloud_run_job
                     WHERE kind IN (%s)
                       AND ((state = ? AND available_at <= ?)
                            OR (state = ? AND lease_until < ?))
                     ORDER BY available_at, created_at
                     LIMIT 1
                     FOR UPDATE SKIP LOCKED
                )
                UPDATE cloud_run_job j
                   SET state = ?, lease_owner = ?, lease_until = ?,
                       attempts = attempts + 1, updated_at = ?
                  FROM candidate c
                 WHERE j.run_id = c.run_id
                RETURNING j.*
                """.formatted(placeholders);
        var row = db.query(sql, args.toArray()).one(Row.class);
        if (row.isEmpty()) return Optional.empty();
        Row r = row.get();
        int attempts = r.asInt("attempts") == null ? 0 : r.asInt("attempts");
        try {
            return Optional.of(new Claimed(toJob(r), attempts));
        } catch (RuntimeException e) {
            // 坏 payload 不能每次领取都抛异常后停在 LEASED 反复过期重领：立即落 FAILED 终态。
            String runId = r.asString("run_id");
            try {
                db.execute("UPDATE cloud_run_job SET state = ?, lease_owner = NULL, "
                        + "lease_until = NULL, last_error = ?, updated_at = ? "
                        + "WHERE run_id = ? AND state = ? AND lease_owner = ? AND attempts = ?",
                    FAILED, "payload 无法解析: " + e.getMessage(), System.currentTimeMillis(),
                    runId, LEASED, workerId, attempts);
            } catch (RuntimeException markErr) {
                LOG.warn("[cloud-runner] 标记坏 payload 任务失败时出错 run={}: {}",
                    runId, markErr.getMessage());
            }
            LOG.warn("[cloud-runner] 任务 payload 无法解析，已标记 FAILED run={}: {}",
                runId, e.getMessage());
            // 保留可诊断的显式失败（调用方/测试期待拒绝坏 payload），但已落 FAILED 不再反复领取。
            throw e;
        }
    }

    /**
     * 延长租约；返回 false 表示租约已经丢失（可能被另一个 Worker 领取，或同 Worker 的
     * 新 attempt 已重新领取）。必须同时匹配 ownerId + attempt，防止旧心跳延长新租约。
     */
    public boolean heartbeat(RunId id, RunLease taskLease, Duration lease) {
        long now = System.currentTimeMillis();
        long leaseUntil = now + Math.max(1_000, lease.toMillis());
        // 已过期的租约不算“仍持有”：返回 false 让 Worker 停手，而不是把过期租约续回来。
        return db.execute("UPDATE cloud_run_job SET lease_until = ?, updated_at = ? "
                + "WHERE run_id = ? AND state = ? AND lease_owner = ? AND attempts = ? "
                + "AND lease_until > ?",
            leaseUntil, now, id.value(), LEASED, taskLease.ownerId(), taskLease.attempt(), now)
            .rows() > 0;
    }

    public boolean complete(RunId id, RunLease taskLease) {
        return finish(id, taskLease, DONE, null);
    }

    public boolean fail(RunId id, RunLease taskLease, String error) {
        return finish(id, taskLease, FAILED, error);
    }

    /** 未到最大重试次数时重新入队，保留 attempts 供 Worker 做上限判断。 */
    public boolean retry(RunId id, RunLease taskLease, Duration delay, String error) {
        long now = System.currentTimeMillis();
        long availableAt = now + Math.max(0, delay.toMillis());
        return db.execute("UPDATE cloud_run_job SET state = ?, available_at = ?, lease_owner = NULL, "
                + "lease_until = NULL, last_error = ?, updated_at = ? "
                + "WHERE run_id = ? AND state = ? AND lease_owner = ? AND attempts = ? "
                + "AND lease_until > ?",
            PENDING, availableAt, error, now, id.value(), LEASED, taskLease.ownerId(),
            taskLease.attempt(), now).rows() > 0;
    }

    public Optional<Row> inspect(RunId id) {
        return db.query("SELECT * FROM cloud_run_job WHERE run_id = ?", id.value()).one(Row.class);
    }

    private boolean finish(RunId id, RunLease taskLease, String state, String error) {
        long now = System.currentTimeMillis();
        // 租约过期/被接管/同 Worker 的 attempt 已递增后旧执行都不能落终态：
        // 过期意味着任务可能随时被接管，旧结果不能覆盖新 owner。
        return db.execute("UPDATE cloud_run_job SET state = ?, lease_owner = NULL, lease_until = NULL, "
                + "last_error = ?, updated_at = ? "
                + "WHERE run_id = ? AND state = ? AND lease_owner = ? AND attempts = ? "
                + "AND lease_until > ?",
            state, error, now, id.value(), LEASED, taskLease.ownerId(), taskLease.attempt(), now)
            .rows() > 0;
    }

    private static Job toJob(Row row) {
        Map<String, String> payload = new LinkedHashMap<>();
        String raw = row.asString("payload");
        if (raw != null && !raw.isBlank()) {
            try {
                JsonObject object = JsonUtils.parseObject(raw);
                if (object == null) {
                    throw new IllegalStateException("cloud_run_job.payload 不是 JSON object");
                }
                object.toMap().forEach((key, value) ->
                    payload.put(key, value == null ? "" : String.valueOf(value)));
            } catch (RuntimeException e) {
                throw new IllegalStateException("cloud_run_job.payload 无法解析，拒绝执行空输入 run: "
                    + row.asString("run_id"), e);
            }
        }
        return new Job(RunId.of(row.asString("run_id")), row.asString("kind"),
            row.asString("account_id") == null ? "" : row.asString("account_id"), payload);
    }

    public record Claimed(Job job, int attempts) {}
}
