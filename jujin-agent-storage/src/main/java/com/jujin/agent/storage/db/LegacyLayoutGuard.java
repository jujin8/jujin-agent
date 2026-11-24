package com.jujin.agent.storage.db;

import com.jujin.agent.storage.StoragePaths;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 旧 5 库布局的启动守卫。
 *
 * <p>四库布局把 fundamental/event/snapshot 合并成 reference.db。**不做自动迁移**：
 * 迁移需要复制大文件、ATTACH 三个源库、逐表校验，必须由人显式确认数据根；
 * 启动时顺手做，失败一半会留下"一半在旧库、一半在新库"的状态。
 *
 * <p>所以这里的策略是：<b>看到旧布局就拒绝启动</b>，并给出可执行命令 ——
 * 绝不能新建一个空 reference.db 让旧数据"看起来不存在"。
 */
public final class LegacyLayoutGuard {

    private LegacyLayoutGuard() {}

    /**
     * @throws IllegalStateException 数据根是旧布局（有旧库文件但没有 reference.db）
     */
    public static void requireNoLegacyLayout(Path dataDir) {
        if (dataDir == null) return;
        // IoC 注入的 Path 可能是 lazy proxy（jdk.proxy…）：Files.isDirectory(proxy) 在
        // JDK 的 Unix 快路径上会抛 ProviderMismatchException。resolve(".") 会委托到真实
        // UnixPath，先归一化再查（这也是 PublicDatabases 里其余路径都安全的原因）。
        Path dir = dataDir.resolve(".");
        if (!Files.isDirectory(dir)) return;
        if (Files.isRegularFile(dir.resolve(StoragePaths.DB_REFERENCE))) return;

        List<String> legacy = new ArrayList<>();
        for (String name : StoragePaths.LEGACY_PUBLIC_DBS) {
            if (Files.isRegularFile(dir.resolve(name))) legacy.add(name);
        }
        if (legacy.isEmpty()) return;

        throw legacyFailure(legacy, "");
    }

    /**
     * 容器可能先按 {@code freeway.db.url} 建出一个**空的** reference.db；
     * 因此启动引导里还要做一次"数据层"检查：旧库文件在、但 reference 九表全空 → 仍是旧布局。
     *
     * @throws IllegalStateException 旧布局未被迁移（reference 只是空壳）
     */
    public static void requireNoSilentLegacy(Database reference, Path dataDir) {
        if (reference == null || dataDir == null) return;
        // IoC 注入的 Path 可能是 lazy proxy：Files.isDirectory(proxy) 会 ProviderMismatch，先归一化
        Path dir = dataDir.resolve(".");
        if (!Files.isDirectory(dir)) return;
        List<String> legacy = new ArrayList<>();
        for (String name : StoragePaths.LEGACY_PUBLIC_DBS) {
            if (Files.isRegularFile(dir.resolve(name))) legacy.add(name);
        }
        if (legacy.isEmpty()) return;
        if (referenceRowCount(reference) > 0) return;   // 已迁移（哪怕旧文件还留着）
        throw legacyFailure(legacy, "（reference.db 存在但九张表全空，可能只是主库空壳）");
    }

    private static long referenceRowCount(Database reference) {
        long total = 0;
        for (String table : List.of("fin_data", "news", "announcements", "valuation",
                "margin", "fundflow", "consensus", "sector_snapshot", "sector_heat")) {
            try {
                total += reference.query("SELECT COUNT(*) FROM " + table)
                    .one(Long.class).orElse(0L);
            } catch (RuntimeException ignored) {
                // 表不存在（空壳或尚未迁移）→ 计 0
            }
        }
        return total;
    }

    private static IllegalStateException legacyFailure(List<String> legacy, String suffix) {
        return new IllegalStateException(
            "检测到旧 5 库布局（" + String.join(", ", legacy) + "），但 " + StoragePaths.DB_REFERENCE
                + " 没有可用数据" + suffix + " —— 本版已把这三个库合并为 reference.db，"
                + "不会自动迁移（避免半迁移状态，也不在旧数据根里建空库）。请先在一份副本上迁移：\n"
                + "  scripts/migrate-four-db.sh --source <旧数据根> --target <新数据根>\n"
                + "迁移会复制 quote.db/factor.db、把旧库三库的表并入 reference.db，并校验行数；"
                + "源目录只读。迁移完成后用新数据根（JJ_DATA）启动。");
    }
}
