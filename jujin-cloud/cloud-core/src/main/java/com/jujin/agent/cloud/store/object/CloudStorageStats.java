package com.jujin.agent.cloud.store.object;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.store.market.PostgresFactorStore;

import com.jujin.agent.cloud.store.market.CloudDatasets;

import com.jujin.agent.cloud.store.market.CloudDataVersionStore;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.agent.storage.object.ObjectStoragePort;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Cloud 公共数据存储容量与 ingest 概览，用于运维面板/CLI。 */
public final class CloudStorageStats {

    public record DatasetStats(String dataset, String dataVersion, long activeIngestId,
                               long activeRows, long totalRows, long ingestCount) {}

    public record BucketStats(String bucket, long objects, long bytes,
                              long limitBytes, double usedPercent) {}

    public record ObjectTypeStats(String contentType, long objects, long rawBytes,
                                  long storedBytes) {}

    public record Snapshot(Instant generatedAt, List<DatasetStats> datasets,
                           long barPartitionCount, long barDefaultRows,
                           long objectCount, long objectBytes,
                           long objectArchiveCount, long objectArchiveBytes,
                           long objectTotalCount, long objectTotalBytes,
                           long objectStoredBytes, long objectArchiveStoredBytes,
                           long objectOversized, long objectArchiveOversized,
                           String objectBackend, long objectCorrupt,
                           long objectMissingMetadata, long objectOrphanMetadata,
                           List<BucketStats> objectBuckets,
                           List<ObjectTypeStats> objectTypes) {}

    private record Binding(String dataset, String table) {}

    private static final List<Binding> BINDINGS = List.of(
        new Binding("reference.fin_data", "cloud_fin_data"),
        new Binding(CloudDatasets.NEWS, "cloud_news"),
        new Binding(CloudDatasets.ANNOUNCEMENTS, "cloud_announcements"),
        new Binding(CloudDatasets.VALUATION, "cloud_valuation"),
        new Binding(CloudDatasets.MARGIN, "cloud_margin"),
        new Binding(CloudDatasets.FUNDFLOW, "cloud_fundflow"),
        new Binding(CloudDatasets.CONSENSUS, "cloud_consensus"),
        new Binding(CloudDatasets.SECTOR_SNAPSHOT, "cloud_sector_snapshot"),
        new Binding(CloudDatasets.SECTOR_HEAT, "cloud_sector_heat"),
        new Binding(CloudDatasets.BARS, "cloud_bars"),
        new Binding(CloudDatasets.ADJ_FACTOR, "cloud_adj_factor"),
        new Binding(CloudDatasets.DAILY_UNIVERSE, "cloud_daily_universe"),
        new Binding(PostgresFactorStore.FACTOR_DATASET, "cloud_factor_v2"),
        new Binding(PostgresFactorStore.TECH_DATASET, "cloud_tech_v2")
    );

    private final Database db;
    private final CloudDataVersionStore versions;
    private final ObjectStoragePort objectStorage;
    private final long maxObjectBytes;

    public CloudStorageStats(CloudDatabase database, CloudDataVersionStore versions) {
        this(database, versions, null, PostgresObjectStorage.DEFAULT_MAX_OBJECT_BYTES);
    }

    @Inject
    public CloudStorageStats(CloudDatabase database, CloudDataVersionStore versions,
                             ObjectStoragePort objectStorage) {
        this(database, versions, objectStorage,
            objectStorage instanceof CloudObjectStorage objects
                ? objects.maxObjectBytes() : PostgresObjectStorage.DEFAULT_MAX_OBJECT_BYTES);
    }

    public CloudStorageStats(CloudDatabase database, CloudDataVersionStore versions,
                             ObjectStoragePort objectStorage, long maxObjectBytes) {
        this.db = database.db();
        this.versions = versions;
        this.objectStorage = objectStorage;
        this.maxObjectBytes = maxObjectBytes <= 0
            ? PostgresObjectStorage.DEFAULT_MAX_OBJECT_BYTES : maxObjectBytes;
    }

    public Snapshot snapshot() {
        var datasets = new ArrayList<DatasetStats>();
        for (Binding b : BINDINGS) {
            var active = versions.active(b.dataset());
            long activeRows = active.map(a -> countWhere(b.table(), a.ingestId()))
                .orElse(0L);
            datasets.add(new DatasetStats(b.dataset(),
                active.map(CloudDataVersionStore.Active::dataVersion).orElse(null),
                active.map(CloudDataVersionStore.Active::ingestId).orElse(0L),
                activeRows, countAll(b.table()), ingestCount(b.dataset())));
        }
        for (String dataset : versions.datasets(PostgresFactorStore.ARCHIVE_PREFIX)) {
            var active = versions.active(dataset);
            long activeRows = active.map(a -> countWhere("cloud_factor_v2", a.ingestId())
                    + countWhere("cloud_tech_v2", a.ingestId())).orElse(0L);
            datasets.add(new DatasetStats(dataset,
                active.map(CloudDataVersionStore.Active::dataVersion).orElse(null),
                active.map(CloudDataVersionStore.Active::ingestId).orElse(0L),
                activeRows, activeRows, ingestCount(dataset)));
        }
        long partitions = count("SELECT COUNT(*) AS n FROM pg_tables "
            + "WHERE schemaname = current_schema() AND tablename LIKE 'cloud_bars_y%'");
        long defaultRows = countAll("cloud_bars_default");
        long objectCount = count("SELECT COUNT(*) AS n FROM cloud_object");
        long objectBytes = count("SELECT COALESCE(SUM(size_bytes), 0) AS n FROM cloud_object");
        long objectArchiveCount = count("SELECT COUNT(*) AS n FROM cloud_object_archive");
        long objectArchiveBytes = count(
            "SELECT COALESCE(SUM(size_bytes), 0) AS n FROM cloud_object_archive");
        long objectTotalCount = objectCount + objectArchiveCount;
        long objectTotalBytes = objectBytes + objectArchiveBytes;
        long objectStoredBytes = count("SELECT COALESCE(SUM(pg_column_size(content)), 0) AS n "
            + "FROM cloud_object");
        long objectArchiveStoredBytes = count(
            "SELECT COALESCE(SUM(pg_column_size(content)), 0) AS n FROM cloud_object_archive");
        long objectOversized = count("SELECT COUNT(*) AS n FROM cloud_object "
            + "WHERE size_bytes > ?", maxObjectBytes);
        long objectArchiveOversized = count("SELECT COUNT(*) AS n FROM cloud_object_archive "
            + "WHERE size_bytes > ?", maxObjectBytes);
        String objectBackend = "postgres";
        long objectCorrupt = 0, objectMissingMeta = 0, objectOrphans = 0;
        List<BucketStats> objectBuckets = List.of();
        List<ObjectTypeStats> objectTypes = objectTypes("cloud_object");
        if (objectStorage instanceof CloudObjectStorage cloudObjects
                && "s3".equals(cloudObjects.backend())) {
            // S3 对象统计交给 S3 清单/CloudWatch，CLI 不遍历整个物理 bucket。
            objectBackend = "s3";
            objectCount = -1;
            objectBytes = -1;
            objectArchiveCount = 0;
            objectArchiveBytes = 0;
            objectTotalCount = -1;
            objectTotalBytes = -1;
            objectStoredBytes = 0;
            objectArchiveStoredBytes = 0;
            objectOversized = 0;
            objectArchiveOversized = 0;
            objectTypes = List.of();
        }
        return new Snapshot(Instant.now(), List.copyOf(datasets), partitions,
            defaultRows, objectCount, objectBytes, objectArchiveCount, objectArchiveBytes,
            objectTotalCount, objectTotalBytes, objectStoredBytes, objectArchiveStoredBytes,
            objectOversized, objectArchiveOversized, objectBackend,
            objectCorrupt, objectMissingMeta, objectOrphans, objectBuckets, objectTypes);
    }

    private List<ObjectTypeStats> objectTypes(String table) {
        return db.query("SELECT COALESCE(NULLIF(content_type, ''), '(empty)') AS content_type, "
                + "COUNT(*) AS n, COALESCE(SUM(size_bytes), 0) AS raw_bytes, "
                + "COALESCE(SUM(pg_column_size(content)), 0) AS stored_bytes "
                + "FROM " + table + " GROUP BY content_type ORDER BY raw_bytes DESC")
            .list(Row.class).stream()
            .map(r -> new ObjectTypeStats(r.asString("content_type"), r.asLong("n"),
                r.asLong("raw_bytes"), r.asLong("stored_bytes")))
            .toList();
    }

    private long countWhere(String table, long ingestId) {
        return db.query("SELECT COUNT(*) AS n FROM " + table + " WHERE ingest_id = ?", ingestId)
            .one(Row.class).map(r -> r.asLong("n")).orElse(0L);
    }

    private long countAll(String table) {
        return count("SELECT COUNT(*) AS n FROM " + table);
    }

    private long ingestCount(String dataset) {
        return db.query("SELECT COUNT(*) AS n FROM cloud_data_ingest WHERE dataset = ?", dataset)
            .one(Row.class).map(r -> r.asLong("n")).orElse(0L);
    }

    private long count(String sql, Object... args) {
        return db.query(sql, args).one(Row.class).map(r -> r.asLong("n")).orElse(0L);
    }
}
