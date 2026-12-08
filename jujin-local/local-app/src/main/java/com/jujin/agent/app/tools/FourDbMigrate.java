package com.jujin.agent.app.tools;

import com.jujin.agent.local.storage.maintenance.FourDbMigration;

import java.nio.file.Path;

/**
 * CLI 入口：旧 5 库布局 → 四库布局（副本迁移）。
 *
 * <p>迁移逻辑在 {@code storage.maintenance.FourDbMigration}（storage 模块内可直连
 * storage.db；app 只做参数解析）。
 *
 * <pre>
 *   java -cp jujin-agent.jar com.jujin.agent.app.tools.FourDbMigrate \
 *        --source=/path/to/old-data --target=/path/to/new-data
 * </pre>
 */
public final class FourDbMigrate {

    private FourDbMigrate() {}

    public static void main(String[] args) throws Exception {
        Path source = null, target = null;
        boolean allowLive = false;
        for (String a : args) {
            if (a.startsWith("--source=")) source = Path.of(a.substring("--source=".length()));
            else if (a.startsWith("--target=")) target = Path.of(a.substring("--target=".length()));
            else if (a.equals("--allow-live-source")) allowLive = true;
            else if (a.equals("--help") || a.equals("-h")) {
                System.out.println("用法: FourDbMigrate --source=<旧数据根> --target=<新数据根> "
                    + "[--allow-live-source]");
                return;
            } else throw new IllegalArgumentException("未知参数: " + a);
        }
        if (source == null || target == null) {
            throw new IllegalArgumentException("必须同时给 --source= 与 --target=（"
                + "用法: FourDbMigrate --source=<旧数据根> --target=<新数据根>）");
        }
        run(source.toAbsolutePath().normalize(), target.toAbsolutePath().normalize(), allowLive);
    }

    /** 供脚本/测试调用（默认拒绝运行中的 WAL 源）。 */
    static void run(Path source, Path target) throws Exception {
        FourDbMigration.run(source, target, false);
    }

    static void run(Path source, Path target, boolean allowLive) throws Exception {
        FourDbMigration.run(source, target, allowLive);
    }
}
