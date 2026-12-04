package com.jujin.agent.cloud;

import com.jujin.agent.cloud.store.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.CloudStorageStats;
import com.jujin.agent.cloud.store.CloudObjectStorage;
import com.jujin.agent.storage.StoragePaths;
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
            var objects = new CloudObjectStorage(database, symbols, StoragePaths.data());
            var stats = new CloudStorageStats(database, versions, objects).snapshot();
            System.out.println("generatedAt=" + stats.generatedAt());
            System.out.printf("bars partitions=%d defaultRows=%d%n",
                stats.barPartitionCount(), stats.barDefaultRows());
            System.out.printf("objects backend=%s count=%d bytes=%d corrupt=%d missingMeta=%d orphanMeta=%d%n",
                stats.objectBackend(), stats.objectCount(), stats.objectBytes(),
                stats.objectCorrupt(), stats.objectMissingMetadata(), stats.objectOrphanMetadata());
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
