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

    @Override
    public Job save(Job job) {
        var existing = get(job.id()).orElse(null);
        if (existing != null && CANCELLED.equals(existing.state())
                && !CANCELLED.equals(job.state())) {
            return existing;
        }
        String data = JsonUtils.toJson(job.data());
        if (existing == null) {
            try {
                db.execute("INSERT INTO cloud_job(job_id, kind, state, percent, message, data, "
                        + "updated_at, version) VALUES (?, ?, ?, ?, ?, ?, ?, 1)",
                    job.id(), job.kind(), job.state(), job.percent(), job.message(), data,
                    System.currentTimeMillis());
                return get(job.id()).orElse(job);
            } catch (RuntimeException conflict) {
                existing = get(job.id()).orElse(null);
                if (existing == null) throw conflict;
            }
        }
        if (CANCELLED.equals(existing.state()) && !CANCELLED.equals(job.state())) return existing;
        int rows = db.execute("UPDATE cloud_job SET state = ?, percent = ?, message = ?, data = ?, "
                + "updated_at = ?, version = version + 1 "
                + "WHERE job_id = ? AND version = ? AND state <> ?",
            job.state(), job.percent(), job.message(), data, System.currentTimeMillis(),
            job.id(), existing.version(), CANCELLED).rows();
        return rows > 0 ? get(job.id()).orElse(job) : get(job.id()).orElse(existing);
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
