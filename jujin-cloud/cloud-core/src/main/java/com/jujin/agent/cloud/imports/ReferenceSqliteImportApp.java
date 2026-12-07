package com.jujin.agent.cloud.imports;

import com.jujin.agent.cloud.CloudStartup;


import com.jujin.agent.cloud.store.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.ReferenceFinDataImporter;
import com.jujin.agent.cloud.store.ReferencePayloadImporter;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.nio.file.Path;

/**
 * 一次性导入 reference.db：fin_data + 新闻/公告/估值/两融/资金流/一致预期/板块。
 *
 * <pre>
 * mvn -pl jujin-agent-cloud exec:java \
 *   -Dexec.mainClass=com.jujin.agent.cloud.imports.ReferenceSqliteImportApp \
 *   -Dexec.args="--source /path/reference.db --data-version 2026-12-01-import-1"
 * </pre>
 */
public final class ReferenceSqliteImportApp {

    private ReferenceSqliteImportApp() {}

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
            var fin = new ReferenceFinDataImporter(database, versions)
                .importAndPromote(source, version);
            System.out.printf("reference.fin_data: ingest=%d rows=%d [%s, %s]%n",
                fin.ingestId(), fin.rowCount(), fin.minDate(), fin.maxDate());
            var results = new ReferencePayloadImporter(database, versions)
                .importAndPromote(source, version);
            for (var r : results) {
                System.out.printf("%s: ingest=%d rows=%d [%s, %s]%n",
                    r.dataset(), r.ingestId(), r.rowCount(), r.minKey(), r.maxKey());
            }
        }
    }
}
