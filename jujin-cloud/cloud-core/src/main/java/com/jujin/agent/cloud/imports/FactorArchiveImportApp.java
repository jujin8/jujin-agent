package com.jujin.agent.cloud.imports;

import com.jujin.agent.cloud.CloudStartup;


import com.jujin.agent.cloud.store.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.FactorArchiveImporter;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.nio.file.Path;

/** 一次性导入 factor-archive/factor-YYYY.db → cloud 年度 archive dataset。 */
public final class FactorArchiveImportApp {

    private FactorArchiveImportApp() {}

    public static void main(String[] args) throws Exception {
        Path archive = null;
        String version = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--archive-dir" -> archive = Path.of(args[++i]);
                case "--data-version" -> version = args[++i];
                default -> throw new IllegalArgumentException("未知参数: " + args[i]);
            }
        }
        if (archive == null || version == null) {
            throw new IllegalArgumentException(
                "用法: --archive-dir <factor-archive> --data-version <version>");
        }
        CloudStartup.prepare();
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        try (var database = new CloudDatabase(symbols)) {
            var versions = new CloudDataVersionStore(database);
            var results = new FactorArchiveImporter(database, versions)
                .importAndPromote(archive, version);
            for (var r : results) {
                System.out.printf("%s year=%d ingest=%d rows=%d [%s, %s]%n",
                    r.dataset(), r.year(), r.ingestId(), r.rowCount(), r.minDate(), r.maxDate());
            }
        }
    }
}
