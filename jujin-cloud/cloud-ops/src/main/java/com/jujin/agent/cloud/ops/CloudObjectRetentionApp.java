package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.config.CloudStartup;


import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.object.CloudObjectRetention;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;

/** 手工触发 cloud 对象归档/清理；也可用 --restore 恢复单个归档对象。 */
public final class CloudObjectRetentionApp {

    private CloudObjectRetentionApp() {}

    public static void main(String[] args) throws Exception {
        int liveDays = 180;
        int archiveDays = 730;
        int batch = 500;
        long maxBytes = 0;
        boolean dryRun = false;
        String restore = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--live-days" -> liveDays = Integer.parseInt(args[++i]);
                case "--archive-days" -> archiveDays = Integer.parseInt(args[++i]);
                case "--batch" -> batch = Integer.parseInt(args[++i]);
                case "--max-bytes" -> maxBytes = Long.parseLong(args[++i]);
                case "--dry-run" -> dryRun = true;
                case "--restore" -> restore = args[++i];
                default -> throw new IllegalArgumentException(
                    "用法: [--live-days n] [--archive-days n] [--batch n] [--max-bytes n] "
                        + "[--dry-run] [--restore bucket/key]");
            }
        }
        CloudStartup.prepare();
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        try (var database = new CloudDatabase(symbols)) {
            long limit = maxBytes > 0 ? maxBytes
                : parseLong(symbols.resolve("agent.object.max-bytes", "8388608"),
                    com.jujin.agent.cloud.store.object.PostgresObjectStorage.DEFAULT_MAX_OBJECT_BYTES);
            var retention = new CloudObjectRetention(database, limit);
            if (restore != null) {
                int slash = restore.indexOf('/');
                if (slash <= 0) throw new IllegalArgumentException("--restore 格式是 bucket/key");
                boolean ok = retention.restore(restore.substring(0, slash), restore.substring(slash + 1));
                System.out.printf("cloud object restore %s: %s%n", restore, ok ? "ok" : "not-found");
                return;
            }
            var report = retention.archiveAndPurge(liveDays, archiveDays, batch, dryRun);
            System.out.printf("cloud object retention%s: archived=%d purged=%d oversized=%d%n",
                report.dryRun() ? " (dry-run)" : "", report.archived(), report.purged(),
                report.oversized());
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
