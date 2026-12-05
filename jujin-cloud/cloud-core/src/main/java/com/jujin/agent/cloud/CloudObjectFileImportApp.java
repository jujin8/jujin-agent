package com.jujin.agent.cloud;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.CloudObjectFileImporter;
import com.jujin.agent.cloud.store.PostgresObjectStorage;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.nio.file.Path;

/** 一次性导入旧 file/共享卷对象到 PostgreSQL cloud_object。 */
public final class CloudObjectFileImportApp {

    private CloudObjectFileImportApp() {}

    public static void main(String[] args) throws Exception {
        Path root = null;
        boolean dryRun = false;
        boolean overwrite = false;
        long maxBytes = 0;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--root" -> root = Path.of(args[++i]);
                case "--dry-run" -> dryRun = true;
                case "--overwrite" -> overwrite = true;
                case "--max-bytes" -> maxBytes = Long.parseLong(args[++i]);
                default -> throw new IllegalArgumentException(
                    "用法: --root <旧对象根目录> [--dry-run] [--overwrite] [--max-bytes n]");
            }
        }
        if (root == null) throw new IllegalArgumentException("缺少 --root");
        CloudStartup.prepare();
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        try (var database = new CloudDatabase(symbols)) {
            long limit = maxBytes > 0 ? maxBytes
                : parseLong(symbols.resolve("agent.object.max-bytes", "33554432"),
                    PostgresObjectStorage.DEFAULT_MAX_OBJECT_BYTES);
            var target = new PostgresObjectStorage(database, limit);
            var report = new CloudObjectFileImporter(root, target, overwrite, dryRun, limit).run();
            System.out.printf("cloud object import%s: scanned=%d imported=%d skipped=%d failed=%d bytes=%d%n",
                dryRun ? " (dry-run)" : "", report.scanned(), report.imported(), report.skipped(),
                report.failed(), report.bytes());
            for (String error : report.errors()) System.out.println("  " + error);
            if (report.failed() > 0) System.exit(2);
        }
    }

    private static long parseLong(String raw, long fallback) {
        try {
            long v = Long.parseLong(raw == null ? "" : raw.strip());
            return v > 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
