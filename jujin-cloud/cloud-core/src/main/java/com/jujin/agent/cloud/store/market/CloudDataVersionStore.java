package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Optional;

/** 公共数据 staging / active version 账本。 */
public final class CloudDataVersionStore {

    public record Active(long ingestId, String dataVersion) {}

    private final Database db;

    @Inject
    public CloudDataVersionStore(CloudDatabase database) {
        this.db = database.db();
    }

    public long begin(String dataset, String source, String checksum) {
        long now = System.currentTimeMillis();
        return db.query("INSERT INTO cloud_data_ingest(dataset, source, checksum, status, "
                + "started_at) VALUES (?, ?, ?, 'LOADING', ?) RETURNING ingest_id",
                dataset, source, checksum, now).one(Row.class)
            .map(r -> r.asLong("ingest_id")).orElseThrow();
    }

    public void loaded(long ingestId, long rowCount, String minKey, String maxKey) {
        db.execute("UPDATE cloud_data_ingest SET status = 'READY', row_count = ?, "
                + "min_key = ?, max_key = ?, completed_at = ? WHERE ingest_id = ?",
            rowCount, minKey, maxKey, System.currentTimeMillis(), ingestId);
    }

    public void failed(long ingestId, String error) {
        db.execute("UPDATE cloud_data_ingest SET status = 'FAILED', error = ?, "
                + "completed_at = ? WHERE ingest_id = ?",
            error, System.currentTimeMillis(), ingestId);
    }

    /** 源表为空是正常的可选数据集，不应当记成失败；不产生 active version。 */
    public void skipped(long ingestId, String reason) {
        db.execute("UPDATE cloud_data_ingest SET status = 'SKIPPED', error = ?, "
                + "completed_at = ? WHERE ingest_id = ?",
            reason, System.currentTimeMillis(), ingestId);
    }

    public void promote(String dataset, long ingestId, String dataVersion) {
        if (dataset == null || dataset.isBlank()) {
            throw new IllegalArgumentException("promote 需要 dataset");
        }
        if (dataVersion == null || dataVersion.isBlank()) {
            throw new IllegalArgumentException("promote 需要 dataVersion");
        }
        if ("live".equals(dataVersion)) {
            throw new IllegalArgumentException("live 为保留版本名，不能通过批次 promote 写入");
        }
        db.transaction(() -> {
            // 与 ensureLiveIngest 共用同一 dataset advisory lock，串行化版本切换。
            db.query("SELECT pg_advisory_xact_lock(hashtext(?))", dataset).list(Row.class);
            var candidate = db.query("SELECT dataset, status, data_version, started_at "
                    + "FROM cloud_data_ingest WHERE ingest_id = ?", ingestId)
                .one(Row.class).orElse(null);
            if (candidate == null) {
                throw new IllegalStateException("promote 失败：ingest 不存在: " + ingestId);
            }
            String candidateDataset = candidate.asString("dataset");
            if (!dataset.equals(candidateDataset)) {
                throw new IllegalStateException("promote 失败：ingest " + ingestId
                    + " 属于 " + candidateDataset + "，不能发布到 " + dataset);
            }
            String status = candidate.asString("status");
            if ("FAILED".equals(status) || "SKIPPED".equals(status)) {
                throw new IllegalStateException("promote 失败：ingest 状态为 " + status
                    + "，不能发布: " + ingestId);
            }
            // live ingest 由在线写入原地维护，批次 promote 不能接管它的身份/版本标签。
            if ("live".equals(candidate.asString("data_version"))) {
                throw new IllegalStateException(
                    "promote 失败：live ingest 不能通过批次 promote 发布: " + ingestId);
            }
            long now = System.currentTimeMillis();
            var current = db.query("SELECT v.active_ingest_id, i.data_version, i.started_at "
                    + "FROM cloud_data_version v JOIN cloud_data_ingest i "
                    + "ON i.ingest_id = v.active_ingest_id WHERE v.dataset = ?", dataset)
                .one(Row.class).orElse(null);
            if (current != null) {
                long currentId = current.asLong("active_ingest_id");
                boolean currentLive = "live".equals(current.asString("data_version"));
                if (currentId != ingestId) {
                    // 批次版本按开始时间单调推进：早开始、晚结束的过期批次不能覆盖更新的批次。
                    if (!currentLive) {
                        long started = candidate.asLong("started_at");
                        long activeStarted = current.asLong("started_at");
                        if (started < activeStarted
                                || (started == activeStarted && ingestId < currentId)) {
                            throw new IllegalStateException("promote 失败：ingest " + ingestId
                                + " 已过期（active=" + currentId + "）");
                        }
                    }
                    db.execute("UPDATE cloud_data_ingest SET status = 'SUPERSEDED' "
                        + "WHERE ingest_id = ? AND dataset = ?", currentId, dataset);
                }
            }
            db.execute("UPDATE cloud_data_ingest SET status = 'ACTIVE', data_version = ?, "
                    + "completed_at = COALESCE(completed_at, ?), error = NULL "
                    + "WHERE ingest_id = ? AND dataset = ?",
                dataVersion, now, ingestId, dataset);
            db.execute("INSERT INTO cloud_data_version(dataset, active_ingest_id, data_version, "
                    + "promoted_at) VALUES (?, ?, ?, ?) "
                    + "ON CONFLICT (dataset) DO UPDATE SET active_ingest_id = EXCLUDED.active_ingest_id, "
                    + "data_version = EXCLUDED.data_version, promoted_at = EXCLUDED.promoted_at",
                dataset, ingestId, dataVersion, now);
        });
    }

    public Optional<Active> active(String dataset) {
        return db.query("SELECT active_ingest_id, data_version FROM cloud_data_version WHERE dataset = ?",
                dataset).one(Row.class)
            .map(r -> new Active(r.asLong("active_ingest_id"), r.asString("data_version")));
    }

    /**
     * 获取或原子创建 live ingest。
     *
     * <p>跨副本首次写入可能同时发生；用 PostgreSQL 事务级 advisory lock
     * 串行化 "查 active → 创建 → promote"，避免两个 Worker 各建一个 active。
     */
    public Active ensureLiveIngest(String dataset, String source) {
        var result = new java.util.concurrent.atomic.AtomicReference<Active>();
        db.transaction(() -> {
            db.query("SELECT pg_advisory_xact_lock(hashtext(?))", dataset).list(Row.class);
            var current = active(dataset);
            if (current.isPresent()) {
                var owner = db.query("SELECT dataset FROM cloud_data_ingest WHERE ingest_id = ?",
                        current.get().ingestId())
                    .one(Row.class).orElse(null);
                if (owner != null && dataset.equals(owner.asString("dataset"))) {
                    result.set(current.get());
                    return;
                }
            }
            long now = System.currentTimeMillis();
            long ingestId = db.query("INSERT INTO cloud_data_ingest(dataset, source, checksum, "
                    + "status, row_count, data_version, started_at, completed_at) "
                    + "VALUES (?, ?, NULL, 'ACTIVE', 0, 'live', ?, ?) RETURNING ingest_id",
                    dataset, source, now, now).one(Row.class)
                .map(r -> r.asLong("ingest_id")).orElseThrow();
            db.execute("INSERT INTO cloud_data_version(dataset, active_ingest_id, data_version, "
                    + "promoted_at) VALUES (?, ?, 'live', ?) "
                    + "ON CONFLICT (dataset) DO NOTHING", dataset, ingestId, now);
            result.set(active(dataset).orElseThrow());
        });
        return result.get();
    }

    /** live ingest 的跨副本变更版本；无行/旧 schema 返回 0。 */
    public long liveRevision(long ingestId) {
        return db.query("SELECT COALESCE(live_revision, 0) AS r FROM cloud_data_ingest "
                + "WHERE ingest_id = ?", ingestId)
            .one(Long.class).orElse(0L);
    }

    /** live ingest 原地写入后原子递增版本，返回新版本；读侧缓存键必须纳入它。 */
    public long bumpLiveRevision(long ingestId) {
        return db.query("UPDATE cloud_data_ingest "
                + "SET live_revision = COALESCE(live_revision, 0) + 1 "
                + "WHERE ingest_id = ? RETURNING live_revision", ingestId)
            .one(Long.class).orElseThrow(() ->
                new IllegalStateException("live ingest 不存在，无法递增版本: " + ingestId));
    }

    /** 按前缀列出已 active 的数据集（用于 factor archive 年份路由）。 */
    public java.util.List<String> datasets(String prefix) {
        return db.query("SELECT dataset FROM cloud_data_version WHERE dataset LIKE ? ORDER BY dataset",
                prefix + "%").list(Row.class).stream()
            .map(r -> r.asString("dataset")).toList();
    }
}
