package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.config.CloudStartup;


import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.object.CloudStorageStats;
import com.jujin.agent.cloud.store.object.CloudObjectStorage;
import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;

/** 输出 cloud 公共数据/对象存储概览。 */
public final class CloudStorageStatsApp {

    private CloudStorageStatsApp() {}

    public static void main(String[] args) throws Exception {
        CloudStartup.prepare();
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        try (var database = new CloudDatabase(symbols)) {
            var versions = new CloudDataVersionStore(database);
            var objects = new CloudObjectStorage(database, symbols);
            var stats = new CloudStorageStats(database, versions, objects).snapshot();
            System.out.println("generatedAt=" + stats.generatedAt());
            System.out.printf("bars partitions=%d defaultRows=%d%n",
                stats.barPartitionCount(), stats.barDefaultRows());
            System.out.printf("objects backend=%s liveCount=%d liveBytes=%d "
                    + "archiveCount=%d archiveBytes=%d totalCount=%d totalBytes=%d "
                    + "storedBytes=%d archiveStoredBytes=%d "
                    + "oversized=%d archiveOversized=%d "
                    + "corrupt=%d missingMeta=%d orphanMeta=%d%n",
                stats.objectBackend(), stats.objectCount(), stats.objectBytes(),
                stats.objectArchiveCount(), stats.objectArchiveBytes(),
                stats.objectTotalCount(), stats.objectTotalBytes(),
                stats.objectStoredBytes(), stats.objectArchiveStoredBytes(),
                stats.objectOversized(), stats.objectArchiveOversized(),
                stats.objectCorrupt(), stats.objectMissingMetadata(), stats.objectOrphanMetadata());
            for (var t : stats.objectTypes()) {
                System.out.printf("  type=%-32s objects=%d rawBytes=%d storedBytes=%d compression=%.2f%n",
                    t.contentType(), t.objects(), t.rawBytes(), t.storedBytes(),
                    t.rawBytes() == 0 ? 0.0 : (double) t.storedBytes() / t.rawBytes());
            }
            for (var b : stats.objectBuckets()) {
                System.out.printf("  bucket=%s objects=%d bytes=%d limit=%d used=%.1f%%%n",
                    b.bucket(), b.objects(), b.bytes(), b.limitBytes(), b.usedPercent());
            }
            for (var d : stats.datasets()) {
                System.out.printf("%-28s version=%-12s ingest=%d activeRows=%d totalRows=%d ingests=%d%n",
                    d.dataset(), String.valueOf(d.dataVersion()), d.activeIngestId(),
                    d.activeRows(), d.totalRows(), d.ingestCount());
            }
        }
    }
}
