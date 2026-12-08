package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.config.CloudStartup;


import com.jujin.agent.cloud.store.market.CloudBarPartitionMigrator;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;

/** cloud_bars default partition → 年度分区迁移命令。 */
public final class CloudBarPartitionMigratorApp {

    private CloudBarPartitionMigratorApp() {}

    public static void main(String[] args) throws Exception {
        boolean dryRun = false;
        Integer year = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--dry-run" -> dryRun = true;
                case "--year" -> year = Integer.parseInt(args[++i]);
                default -> throw new IllegalArgumentException(
                    "用法: [--year YYYY] [--dry-run]");
            }
        }
        CloudStartup.prepare();
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        try (var database = new CloudDatabase(symbols)) {
            var migrator = new CloudBarPartitionMigrator(database);
            var results = year == null
                ? migrator.migrateAll(dryRun)
                : java.util.List.of(migrator.migrateYear(year, dryRun));
            for (var r : results) {
                System.out.printf("year=%d defaultRows=%d migrated=%d existed=%s dryRun=%s%n",
                    r.year(), r.defaultRows(), r.migratedRows(), r.partitionExisted(), r.dryRun());
            }
        }
    }
}
