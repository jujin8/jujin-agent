package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.config.CloudStartup;


import com.jujin.agent.cloud.store.market.CloudDataRetention;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.util.HashMap;
import java.util.Map;

/** 手工触发公共数据 ingest 清理。 */
public final class CloudDataRetentionApp {

    private CloudDataRetentionApp() {}

    public static void main(String[] args) throws Exception {
        int keep = 1;
        boolean dryRun = false;
        var overrides = new HashMap<String, Integer>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--keep-versions" -> keep = Integer.parseInt(args[++i]);
                case "--keep" -> {
                    String[] parts = args[++i].split("=", 2);
                    if (parts.length != 2) throw new IllegalArgumentException(
                        "--keep 格式必须是 dataset=n");
                    overrides.put(parts[0], Integer.parseInt(parts[1]));
                }
                case "--dry-run" -> dryRun = true;
                default -> throw new IllegalArgumentException(
                    "用法: --keep-versions <n> [--keep dataset=n ...] [--dry-run]");
            }
        }
        CloudStartup.prepare();
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        try (var database = new CloudDatabase(symbols)) {
            var versions = new CloudDataVersionStore(database);
            var result = new CloudDataRetention(database, versions)
                .cleanup(keep, Map.copyOf(overrides), dryRun);
            System.out.printf("cloud data cleanup%s: ingests=%d rows=%d%n",
                dryRun ? " (dry-run)" : "", result.removedIngests(), result.removedRows());
            for (var d : result.datasets()) {
                if (d.removedIngests() > 0) {
                    System.out.printf("  %s: ingests=%d rows=%d%n",
                        d.dataset(), d.removedIngests(), d.removedRows());
                }
            }
        }
    }
}
