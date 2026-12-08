package com.jujin.agent.cloud.store.object;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.freeway.db.Row;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * cloud 对象生命周期：旧对象归档到 {@code cloud_object_archive}，再从 live 表清理；
 * 归档超过保留期后删除。所有操作按时间 cutoff，可 dry-run。
 */
public final class CloudObjectRetention {

    /** dryRun 时 archived/purged 表示“将处理”的数量；oversized 是本轮因超过上限未归档的 live 数。 */
    public record Report(boolean dryRun, int archived, int purged, int oversized) {}

    private final CloudDatabase database;
    private final long maxObjectBytes;

    public CloudObjectRetention(CloudDatabase database) {
        this(database, PostgresObjectStorage.DEFAULT_MAX_OBJECT_BYTES);
    }

    public CloudObjectRetention(CloudDatabase database, long maxObjectBytes) {
        this.database = database;
        this.maxObjectBytes = maxObjectBytes <= 0
            ? PostgresObjectStorage.DEFAULT_MAX_OBJECT_BYTES : maxObjectBytes;
    }

    /**
     * 把 {@code updated_at < now-liveDays} 的对象归档并移出 live；
     * 再删除 {@code archived_at < now-archiveDays} 的归档。
     */
    public Report archiveAndPurge(int liveDays, int archiveDays, int batch, boolean dryRun) {
        int live = Math.max(0, liveDays);
        int archive = Math.max(0, archiveDays);
        int limit = Math.max(1, Math.min(batch, 10_000));
        Instant now = Instant.now();
        Instant liveCutoff = now.minus(live, ChronoUnit.DAYS);
        Instant archiveCutoff = now.minus(archive, ChronoUnit.DAYS);
        int oversized = countLiveOversized(liveCutoff);
        if (dryRun) {
            return new Report(true, countLiveBefore(liveCutoff), countArchiveBefore(archiveCutoff),
                oversized);
        }
        int archived = archiveBatch(liveCutoff, limit);
        int purged = database.db().execute(
            "DELETE FROM cloud_object_archive WHERE archived_at < ?",
            Timestamp.from(archiveCutoff)).rows();
        return new Report(false, archived, Math.max(0, purged), oversized);
    }

    /** 从归档恢复最新版本到 live；找不到返回 false。恢复后删除对应的归档行。 */
    public boolean restore(String bucket, String key) {
        if (bucket == null || bucket.isBlank() || key == null || key.isBlank()) return false;
        Optional<Row> found = database.db().query(
            "SELECT content, content_type, size_bytes, updated_at, archived_at "
                + "FROM cloud_object_archive WHERE bucket = ? AND object_key = ? "
                + "ORDER BY updated_at DESC, archived_at DESC LIMIT 1", bucket, key)
            .one(Row.class);
        if (found.isEmpty()) return false;
        Row row = found.get();
        long size = row.asLong("size_bytes");
        if (size > maxObjectBytes) {
            throw new IllegalStateException("归档对象超过当前单对象上限：" + size
                + " 字节（上限 " + maxObjectBytes + "）: " + bucket + "/" + key);
        }
        database.db().transaction(() -> {
            database.db().execute("""
                INSERT INTO cloud_object(bucket, object_key, content, content_type, size_bytes, updated_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (bucket, object_key) DO UPDATE SET
                    content = EXCLUDED.content,
                    content_type = EXCLUDED.content_type,
                    size_bytes = EXCLUDED.size_bytes,
                    updated_at = EXCLUDED.updated_at
                """, bucket, key, row.asBytes("content"), row.asString("content_type"),
                row.asLong("size_bytes"), Timestamp.from(row.asInstant("updated_at")));
            database.db().execute("DELETE FROM cloud_object_archive "
                    + "WHERE bucket = ? AND object_key = ? AND archived_at = ?",
                bucket, key, Timestamp.from(row.asInstant("archived_at")));
        });
        return true;
    }

    public boolean acquireLease(String owner, long ttlMs) {
        long now = System.currentTimeMillis();
        return database.db().query("INSERT INTO cloud_archive_lease(lease_id, owner, expires_at) "
                + "VALUES ('object-archive', ?, ?) "
                + "ON CONFLICT (lease_id) DO UPDATE SET owner = EXCLUDED.owner, "
                + "expires_at = EXCLUDED.expires_at "
                + "WHERE cloud_archive_lease.expires_at <= ? "
                + "OR cloud_archive_lease.owner = ? RETURNING owner",
            owner, now + Math.max(1, ttlMs), now, owner).one(String.class).isPresent();
    }

    public boolean renewLease(String owner, long ttlMs) {
        long now = System.currentTimeMillis();
        return database.db().execute("UPDATE cloud_archive_lease SET expires_at = ? "
                + "WHERE lease_id = 'object-archive' AND owner = ? AND expires_at > ?",
            now + Math.max(1, ttlMs), owner, now).rows() > 0;
    }

    public void releaseLease(String owner) {
        database.db().execute("UPDATE cloud_archive_lease SET expires_at = 0 "
            + "WHERE lease_id = 'object-archive' AND owner = ?", owner);
    }

    private int archiveBatch(Instant cutoff, int limit) {
        var archived = new java.util.concurrent.atomic.AtomicInteger();
        database.db().transaction(() -> {
            int inserted = database.db().execute("""
                INSERT INTO cloud_object_archive
                    (bucket, object_key, content, content_type, size_bytes, updated_at, archived_at)
                SELECT bucket, object_key, content, content_type, size_bytes, updated_at,
                       CURRENT_TIMESTAMP
                FROM cloud_object
                WHERE updated_at < ? AND size_bytes <= ?
                ORDER BY updated_at
                LIMIT ?
                ON CONFLICT (bucket, object_key, updated_at) DO NOTHING
                """, Timestamp.from(cutoff), maxObjectBytes, limit).rows();
            archived.set(Math.max(0, inserted));
            database.db().execute("""
                DELETE FROM cloud_object o
                USING cloud_object_archive a
                WHERE o.bucket = a.bucket AND o.object_key = a.object_key
                  AND o.updated_at = a.updated_at AND o.updated_at < ?
                """, Timestamp.from(cutoff));
        });
        return archived.get();
    }

    private int countLiveBefore(Instant cutoff) {
        return count("SELECT COUNT(*) AS n FROM cloud_object WHERE updated_at < ?", cutoff);
    }

    private int countLiveOversized(Instant cutoff) {
        return count("SELECT COUNT(*) AS n FROM cloud_object WHERE updated_at < ? "
            + "AND size_bytes > ?", cutoff, maxObjectBytes);
    }

    private int countArchiveBefore(Instant cutoff) {
        return count("SELECT COUNT(*) AS n FROM cloud_object_archive WHERE archived_at < ?", cutoff);
    }

    private int count(String sql, Instant cutoff, Object... extra) {
        Object[] args = new Object[extra.length + 1];
        args[0] = Timestamp.from(cutoff);
        System.arraycopy(extra, 0, args, 1, extra.length);
        return database.db().query(sql, args).one(Row.class)
            .map(r -> r.asInt("n")).orElse(0);
    }
}
