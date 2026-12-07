package com.jujin.agent.cloud.imports;

import com.jujin.agent.cloud.CloudStartup;


import com.jujin.agent.cloud.store.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.CloudFactorCatalog;
import com.jujin.agent.cloud.store.FactorSqliteImporter;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.nio.file.Path;

/** 一次性 SQLite factor.db → Cloud PG v2 compact 导入命令。 */
public final class FactorSqliteImportApp {

    private FactorSqliteImportApp() {}

    public static void main(String[] args) throws Exception {
        Path source = null;
        String version = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--source" -> source = Path.of(args[++i]);
                case "--data-version" -> version = args[++i];
                default -> throw new IllegalArgumentException("未知参数: " + args[i]);
            }
        }
        if (source == null || version == null) {
            throw new IllegalArgumentException(
                "用法: --source <factor.db> --data-version <version>");
        }
        CloudStartup.prepare();
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        try (var database = new CloudDatabase(symbols)) {
            var versions = new CloudDataVersionStore(database);
            var catalog = new CloudFactorCatalog(database);
            var results = new FactorSqliteImporter(database, versions, catalog)
                .importAndPromote(source, version);
            for (var r : results) {
                System.out.printf("%s: ingest=%d rows=%d [%s, %s]%n",
                    r.dataset(), r.ingestId(), r.rowCount(), r.minKey(), r.maxKey());
            }
        }
    }
}
