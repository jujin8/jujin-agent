package com.jujin.agent.cloud.store.job;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.runtime.job.JobStore;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 长任务状态的 Postgres 实现：cloud 多副本共享同一份 job 状态。 */
public final class PostgresJobStore implements JobStore {

    private final Database db;

    @Inject
    public PostgresJobStore(CloudDatabase database) {
        this.db = database.db();
    }

    private static final int MAX_SAVE_ATTEMPTS = 16;

    @Override
    public Job save(Job job) {
        String data = JsonUtils.toJson(job.data());
        for (int attempt = 0; attempt < MAX_SAVE_ATTEMPTS; attempt++) {
            var existing = get(job.id()).orElse(null);
            if (existing != null && CANCELLED.equals(existing.state())
                    && !CANCELLED.equals(job.state())) {
                return existing;
            }
            if (existing == null) {
                try {
                    db.execute("INSERT INTO cloud_job(job_id, kind, state, percent, message, data, "
                            + "updated_at, version) VALUES (?, ?, ?, ?, ?, ?, ?, 1)",
                        job.id(), job.kind(), job.state(), job.percent(), job.message(), data,
                        System.currentTimeMillis());
                    return get(job.id()).orElse(job);
                } catch (RuntimeException insertFailure) {
                    // Another replica may have inserted the same job between get() and INSERT.
                    // Retry against its version; if no row exists this was a real storage failure.
                    if (get(job.id()).isEmpty()) throw insertFailure;
                    Thread.onSpinWait();
                    continue;
                }
            }
            int rows = db.execute("UPDATE cloud_job SET state = ?, percent = ?, message = ?, data = ?, "
                    + "updated_at = ?, version = version + 1 "
                    + "WHERE job_id = ? AND version = ? AND state <> ?",
                job.state(), job.percent(), job.message(), data, System.currentTimeMillis(),
                job.id(), existing.version(), CANCELLED).rows();
            if (rows > 0) return get(job.id()).orElse(job);

            // A concurrent writer won the CAS. Re-read and retry this update instead of
            // returning the other writer's snapshot and silently dropping this caller's save.
            var latest = get(job.id()).orElse(null);
            if (latest != null && CANCELLED.equals(latest.state())
                    && !CANCELLED.equals(job.state())) {
                return latest;
            }
            Thread.onSpinWait();
        }
        throw new IllegalStateException("cloud_job 并发保存冲突，超过重试上限: " + job.id());
    }

    @Override
    public Optional<Job> get(String id) {
        return db.query("SELECT * FROM cloud_job WHERE job_id = ?", id)
            .one(Row.class).map(PostgresJobStore::toJob);
    }

    @Override
    public Optional<Job> latest(String kind) {
        return db.query("SELECT * FROM cloud_job WHERE kind = ? ORDER BY updated_at DESC LIMIT 1", kind)
            .one(Row.class).map(PostgresJobStore::toJob);
    }

    @Override
    public List<Job> recent(String kind, int limit) {
        var out = new ArrayList<Job>();
        for (Row row : db.query("SELECT * FROM cloud_job WHERE kind = ? "
                + "ORDER BY updated_at DESC LIMIT ?", kind, Math.max(0, limit)).list(Row.class)) {
            out.add(toJob(row));
        }
        return List.copyOf(out);
    }

    @Override
    public boolean cancel(String id, String reason) {
        return db.execute("UPDATE cloud_job SET state = ?, message = ?, updated_at = ?, "
                + "version = version + 1 WHERE job_id = ? AND state IN (?, ?)",
            CANCELLED, reason, System.currentTimeMillis(), id, RUNNING, INTERRUPTED).rows() > 0;
    }

    @Override
    public boolean isCancelled(String id) {
        return get(id).map(j -> CANCELLED.equals(j.state())).orElse(false);
    }

    @Override
    public int interruptRunning(String kind, String reason) {
        return db.execute("UPDATE cloud_job SET state = ?, message = ?, updated_at = ?, "
                + "version = version + 1 WHERE kind = ? AND state = ?",
            INTERRUPTED, reason, System.currentTimeMillis(), kind, RUNNING).rows();
    }

    private static Job toJob(Row row) {
        Map<String, Object> data = Map.of();
        String raw = row.asString("data");
        if (raw != null && !raw.isBlank()) {
            try {
                var parsed = JsonUtils.parseObject(raw);
                if (parsed == null) throw new IllegalStateException("cloud_job.data 不是 JSON object");
                data = parsed.toMap();
            } catch (RuntimeException e) {
                throw new IllegalStateException("cloud_job.data 无法解析，拒绝把任务快照降级为空数据: "
                    + row.asString("job_id"), e);
            }
        }
        return new Job(row.asString("job_id"), row.asString("kind"), row.asString("state"),
            row.asLong("percent") == null ? 0 : row.asLong("percent").intValue(),
            row.asString("message"), data,
            row.asLong("updated_at") == null ? 0 : row.asLong("updated_at"),
            row.asLong("version") == null ? 0 : row.asLong("version"));
    }
}
