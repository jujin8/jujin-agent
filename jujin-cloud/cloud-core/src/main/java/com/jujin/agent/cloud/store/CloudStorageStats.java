package com.jujin.agent.cloud.store;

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

    public record Snapshot(Instant generatedAt, List<DatasetStats> datasets,
                           long barPartitionCount, long barDefaultRows,
                           long objectCount, long objectBytes,
                           String objectBackend, long objectCorrupt,
                           long objectMissingMetadata, long objectOrphanMetadata,
                           List<BucketStats> objectBuckets) {}

    private record Binding(String dataset, String table) {}

    private static final List<Binding> BINDINGS = List.of(
        new Binding("reference.fin_data", "cloud_fin_data"),
        new Binding(ReferencePayloadImporter.NEWS, "cloud_news"),
        new Binding(ReferencePayloadImporter.ANNOUNCEMENTS, "cloud_announcements"),
        new Binding(ReferencePayloadImporter.VALUATION, "cloud_valuation"),
        new Binding(ReferencePayloadImporter.MARGIN, "cloud_margin"),
        new Binding(ReferencePayloadImporter.FUNDFLOW, "cloud_fundflow"),
        new Binding(ReferencePayloadImporter.CONSENSUS, "cloud_consensus"),
        new Binding(ReferencePayloadImporter.SECTOR_SNAPSHOT, "cloud_sector_snapshot"),
        new Binding(ReferencePayloadImporter.SECTOR_HEAT, "cloud_sector_heat"),
        new Binding(QuoteSqliteImporter.BARS, "cloud_bars"),
        new Binding(QuoteSqliteImporter.ADJ_FACTOR, "cloud_adj_factor"),
        new Binding(QuoteSqliteImporter.DAILY_UNIVERSE, "cloud_daily_universe"),
        new Binding(PostgresFactorStore.FACTOR_DATASET, "cloud_factor_v2"),
        new Binding(PostgresFactorStore.TECH_DATASET, "cloud_tech_v2")
    );

    private final Database db;
    private final CloudDataVersionStore versions;
    private final ObjectStoragePort objectStorage;

    public CloudStorageStats(CloudDatabase database, CloudDataVersionStore versions) {
        this(database, versions, null);
    }

    @Inject
    public CloudStorageStats(CloudDatabase database, CloudDataVersionStore versions,
                             ObjectStoragePort objectStorage) {
        this.db = database.db();
        this.versions = versions;
        this.objectStorage = objectStorage;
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
            + "WHERE tablename LIKE 'cloud_bars_y%'");
        long defaultRows = countAll("cloud_bars_default");
        long objectCount = count("SELECT COUNT(*) AS n FROM cloud_object");
        long objectBytes = count("SELECT COALESCE(SUM(size_bytes), 0) AS n FROM cloud_object");
        String objectBackend = "postgres";
        long objectCorrupt = 0, objectMissingMeta = 0, objectOrphans = 0;
        List<BucketStats> objectBuckets = List.of();
        if (objectStorage instanceof CloudObjectStorage cloudObjects
                && "s3".equals(cloudObjects.backend())) {
            // S3 对象统计交给 S3 清单/CloudWatch，CLI 不遍历整个物理 bucket。
            objectBackend = "s3";
            objectCount = -1;
            objectBytes = -1;
        } else if (objectStorage instanceof CloudObjectStorage cloudObjects
                && cloudObjects.usingFilesystem()) {
            objectBackend = cloudObjects.backend();
            try {
                var audit = cloudObjects.auditFiles().orElse(null);
                if (audit != null) {
                    objectCount = audit.objects();
                    objectBytes = audit.bytes();
                    objectCorrupt = audit.corrupt();
                    objectMissingMeta = audit.missingMetadata();
                    objectOrphans = audit.orphanMetadata();
                    objectBuckets = audit.buckets().entrySet().stream()
                        .map(e -> {
                            long bucketLimit = cloudObjects.bucketLimitBytes(e.getKey());
                            return new BucketStats(e.getKey(), e.getValue().objects(),
                                e.getValue().bytes(), bucketLimit,
                                bucketLimit > 0
                                    ? e.getValue().bytes() * 100.0 / bucketLimit : 0);
                        })
                        .sorted(java.util.Comparator.comparing(BucketStats::bucket))
                        .toList();
                }
            } catch (java.io.IOException e) {
                objectBackend = "filesystem-error";
            }
        }
        return new Snapshot(Instant.now(), List.copyOf(datasets), partitions,
            defaultRows, objectCount, objectBytes, objectBackend,
            objectCorrupt, objectMissingMeta, objectOrphans, objectBuckets);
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
