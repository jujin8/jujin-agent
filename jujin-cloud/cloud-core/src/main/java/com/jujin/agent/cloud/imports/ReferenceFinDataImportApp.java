package com.jujin.agent.cloud.imports;

import com.jujin.agent.cloud.CloudStartup;


import com.jujin.agent.cloud.store.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.ReferenceFinDataImporter;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.nio.file.Path;

/**
 * 一次性 SQLite reference.db → Cloud PG fin_data 导入命令。
 *
 * <pre>
 * mvn -pl jujin-agent-cloud exec:java \
 *   -Dexec.mainClass=com.jujin.agent.cloud.imports.ReferenceFinDataImportApp \
 *   -Dexec.args="--source /path/reference.db --data-version 2026-12-01-import-1"
 * </pre>
 */
public final class ReferenceFinDataImportApp {

    private ReferenceFinDataImportApp() {}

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
                "用法: --source <reference.db> --data-version <version>");
        }
        CloudStartup.prepare();
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        try (var database = new CloudDatabase(symbols)) {
            var versions = new CloudDataVersionStore(database);
            var importer = new ReferenceFinDataImporter(database, versions);
            var result = importer.importAndPromote(source, version);
            System.out.printf("reference.fin_data imported: ingest=%d rows=%d [%s, %s] version=%s%n",
                result.ingestId(), result.rowCount(), result.minDate(), result.maxDate(),
                result.dataVersion());
        }
    }
}
