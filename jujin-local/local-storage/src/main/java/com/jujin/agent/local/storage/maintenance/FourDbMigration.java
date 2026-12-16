package com.jujin.agent.local.storage.maintenance;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.Row;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 旧 5 库布局 → 四库布局的**副本迁移工具**。
 *
 * <p>旧布局：{@code quote.db / fundamental.db / event.db / snapshot.db / factor.db}；
 * 新布局：{@code quote.db / reference.db / factor.db}（+ 私有账户库）。
 *
 * <p>行为：
 * <ol>
 *   <li>目标是全新目录（不存在或为空）——已存在的内容一律不覆盖；</li>
 *   <li>复制 quote.db / factor.db（连同 -wal/-shm）；</li>
 *   <li>在目标建 reference.db（走 V600 迁移），把源 fundamental/event/snapshot 的表
 *       {@code INSERT INTO … SELECT} 过去；</li>
 *   <li>逐表核对行数（源 vs 目标）；</li>
 *   <li><b>源目录只读</b>：不直接 ATTACH 源库（WAL 库在只读连接上也可能生成
 *       -wal/-shm），而是把源库复制到目标目录下的临时文件再 ATTACH，用完删除 ——
 *       源目录全程只有读操作。</li>
 * </ol>
 *
 * <p>用法：
 * <pre>
 *   java -cp jujin-agent.jar com.jujin.agent.app.tools.FourDbMigrate \
 *        --source /path/to/old-data --target /path/to/new-data
 * </pre>
 */
public final class FourDbMigration {

    /** 旧库 → 需要搬运的表（与 V600 的 reference schema 对应）。 */
    private static final Map<String, List<String>> LEGACY_TABLES = Map.of(
        StoragePaths.LEGACY_DB_FUNDAMENTAL, List.of("fin_data"),
        StoragePaths.LEGACY_DB_EVENT, List.of("news", "announcements"),
        StoragePaths.LEGACY_DB_SNAPSHOT, List.of("valuation", "margin", "fundflow",
            "consensus", "sector_snapshot", "sector_heat"));

    private FourDbMigration() {}

    public static void main(String[] args) throws Exception {
        Path source = null, target = null;
        for (String a : args) {
            if (a.startsWith("--source=")) source = Path.of(a.substring("--source=".length()));
            else if (a.startsWith("--target=")) target = Path.of(a.substring("--target=".length()));
            else if (a.equals("--help") || a.equals("-h")) {
                System.out.println("用法: FourDbMigrate --source=<旧数据根> --target=<新数据根>");
                return;
            } else throw new IllegalArgumentException("未知参数: " + a);
        }
        if (source == null || target == null) {
            throw new IllegalArgumentException("必须同时给 --source= 与 --target=（"
                + "用法: FourDbMigrate --source=<旧数据根> --target=<新数据根>）");
        }
        run(source.toAbsolutePath().normalize(), target.toAbsolutePath().normalize());
    }

    public static void run(Path source, Path target) throws Exception {
        run(source, target, false);
    }

    /**
     * @param allowLiveSource 源库仍有未 checkpoint 的 WAL（app 未停）时是否继续。
     *                        默认 **拒绝**：要求先停服让其 checkpoint；加 --allow-live-source
     *                        则用只读一致快照（VACUUM INTO）继续。
     */
    public static void run(Path source, Path target, boolean allowLiveSource) throws Exception {
        validate(source, target);
        assertSourceQuiescent(source, allowLiveSource);

        System.out.println("== FourDbMigrate");
        System.out.println("源: " + source);
        System.out.println("目标: " + target);

        Files.createDirectories(target);
        snapshotInto(source.resolve(StoragePaths.DB_QUOTE), target.resolve(StoragePaths.DB_QUOTE), allowLiveSource);
        snapshotInto(source.resolve(StoragePaths.DB_FACTOR), target.resolve(StoragePaths.DB_FACTOR), allowLiveSource);
        System.out.println("已生成 quote.db / factor.db 的一致性快照（源库只读）");

        Path referenceFile = target.resolve(StoragePaths.DB_REFERENCE);
        List<Path> attachedTemp = new ArrayList<>();
        try (Database db = open(referenceFile)) {
            PublicDatabases.migrate(db, StoragePaths.DB_REFERENCE);
            System.out.println("已建 reference.db（V600 schema）");

            for (var e : LEGACY_TABLES.entrySet()) {
                Path legacy = source.resolve(e.getKey());
                if (!Files.isRegularFile(legacy)) {
                    System.out.println("跳过（源不存在）: " + e.getKey());
                    continue;
                }
                String alias = "legacy_" + e.getKey().replace('.', '_').replace('-', '_');
                String attachedFrom = attachSource(db, legacy, alias, target, attachedTemp, allowLiveSource);
                try {
                    for (String table : e.getValue()) {
                        if (!tableExists(db, alias, table)) {
                            System.out.println("  跳过（源无此表）: " + e.getKey() + "." + table);
                            continue;
                        }
                        long sourceRows = count(db, alias + "." + table);
                        db.transaction(() -> db.execute(
                            "INSERT INTO main." + table + " SELECT * FROM " + alias + "." + table));
                        long targetRows = count(db, "main." + table);
                        if (sourceRows != targetRows) {
                            throw new IllegalStateException("行数不一致 " + table + ": 源 "
                                + sourceRows + " → 目标 " + targetRows);
                        }
                        System.out.println("  " + table + ": " + targetRows + " 行");
                    }
                } finally {
                    db.execute("DETACH DATABASE " + alias);
                }
                System.out.println("已合并 " + e.getKey() + "（attach: " + attachedFrom + "）");
            }

            System.out.println("== 行数复核");
            for (var e : LEGACY_TABLES.entrySet()) {
                for (String table : e.getValue()) {
                    System.out.println("  " + table + ": " + count(db, "main." + table));
                }
            }
        } finally {
            // 无论成功或中途失败都清理临时副本及其 SQLite sidecar，避免重试被"目标目录非空"挡住。
            for (Path tmp : attachedTemp) {
                deleteTempWithSidecars(tmp);
            }
        }
        System.out.println("== 完成（源目录未被写入）");
    }

    private static void validate(Path source, Path target) throws IOException {
        if (!Files.isDirectory(source)) {
            throw new IllegalArgumentException("源数据根不存在: " + source);
        }
        if (!Files.isRegularFile(source.resolve(StoragePaths.DB_QUOTE))) {
            throw new IllegalArgumentException("源数据根缺少 quote.db: " + source);
        }
        if (source.equals(target)) {
            throw new IllegalArgumentException("源与目标相同：迁移必须写到新的目录");
        }
        boolean legacyPresent = StoragePaths.LEGACY_PUBLIC_DBS.stream()
            .anyMatch(n -> Files.isRegularFile(source.resolve(n)));
        if (!legacyPresent) {
            throw new IllegalArgumentException("源看起来不是旧 5 库布局（没有 fundamental/event/snapshot 任一）: "
                + source);
        }
        if (Files.exists(target)) {
            if (!Files.isDirectory(target)) {
                throw new IllegalArgumentException("目标已存在且不是目录: " + target);
            }
            try (var list = Files.list(target)) {
                if (list.findAny().isPresent()) {
                    throw new IllegalArgumentException("目标目录非空（默认不覆盖）: " + target);
                }
            }
        }
    }

    private static String sqlPath(Path file) {
        return file.toAbsolutePath().toString().replace("'", "''");
    }

    private static Database open(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        return Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
    }

    /**
     * 源库必须没有"未 checkpoint 的 WAL"（= app 已停）。默认拒绝，避免拿到半写状态。
     * 传 {@code allowLiveSource} 时只告警，并使用只读一致快照继续。
     */
    private static void assertSourceQuiescent(Path source, boolean allowLiveSource) {
        var live = new ArrayList<String>();
        for (String db : List.of(StoragePaths.DB_QUOTE, StoragePaths.DB_FACTOR,
                StoragePaths.LEGACY_DB_FUNDAMENTAL, StoragePaths.LEGACY_DB_EVENT,
                StoragePaths.LEGACY_DB_SNAPSHOT)) {
            Path file = source.resolve(db);
            if (!Files.isRegularFile(file)) continue;
            Path wal = file.resolveSibling(file.getFileName() + "-wal");
            Path shm = file.resolveSibling(file.getFileName() + "-shm");
            try {
                if ((Files.isRegularFile(wal) && Files.size(wal) > 0) || Files.isRegularFile(shm)) {
                    live.add(db);
                }
            } catch (IOException ignored) {
                // 读不到侧车状态不阻塞；下面的快照本身仍是一致的
            }
        }
        if (live.isEmpty()) return;
        String msg = "源库仍有未 checkpoint 的 WAL（-wal/-shm 存在）：" + live
            + "。请先停止 app 并让它完成 checkpoint 再迁移；"
            + "确认可用只读一致快照时加 --allow-live-source。";
        if (!allowLiveSource) throw new IllegalStateException(msg);
        System.out.println("⚠ " + msg + "（已按 --allow-live-source 继续，使用只读快照）");
    }

    /**
     * 生成源库的一致性快照。
     *
     * <p><b>默认（源已停/已 checkpoint）</b>：主文件本身就是一致快照，直接复制；
     * 不复制 {@code -wal/-shm}（quiescent 校验已保证它们不存在或为空），
     * 也**不打开源库** —— 避免只读连接在源目录生成空的 -shm/-wal。
     *
     * <p><b>--allow-live-source</b>：用 {@code VACUUM INTO} 读取当前可见内容（含 WAL），
     * 代价是打开源库本身可能在源目录创建/触碰 {@code -shm/-wal}（已获用户显式同意）。
     */
    private static void snapshotInto(Path src, Path dst, boolean allowLive) throws IOException {
        if (!Files.isRegularFile(src)) return;
        Files.deleteIfExists(dst);
        if (!allowLive) {
            Files.copy(src, dst);
            return;
        }
        try (var db = openLiveReadOnly(src)) {
            db.execute("VACUUM INTO '" + sqlPath(dst) + "'");
        }
    }

    /**
     * 运行中源的读取连接：{@code mode=ro} URI（VACUUM INTO 会写**目标**，不能用 query_only）。
     * 不支持 URI 时退回普通连接，并提示可能在源目录产生侧车。
     */
    private static Database openLiveReadOnly(Path file) {
        try {
            return Database.create(PoolConfig.defaults(
                StoragePaths.SQLITE_URL_PREFIX + file.toUri() + "?mode=ro",
                StoragePaths.SQLITE_USER, ""));
        } catch (RuntimeException e) {
            System.out.println("  ⚠ 只读 URI 打开失败，退回普通连接（仅执行 VACUUM INTO 读源）: "
                + e.getMessage());
            return Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrlPlain(file), StoragePaths.SQLITE_USER, ""));
        }
    }

    /**
     * 读取源库用的 ATTACH —— **永远 attach 副本，不 attach 源路径**。
     *
     * <p>为什么不直接 {@code mode=ro} attach 源库：SQLite 打开 WAL 模式的库时，
     * 即使在只读连接上也可能在源目录创建/触碰 {@code -wal}、{@code -shm}；
     * "源目录绝不写入"是硬约束，因此这里先把源文件复制到目标目录下的临时文件
     * （复制是纯读操作），ATTACH 副本，用完删除。
     *
     * @return 实际 attach 的来源（总是临时副本），用于日志
     */
    private static String attachSource(Database db, Path legacy, String alias, Path target,
                                       List<Path> tempFiles, boolean allowLive) throws IOException {
        Path tmp = target.resolve("." + legacy.getFileName() + ".migrating.tmp");
        // 默认（源已停并 checkpoint）直接复制主文件即一致快照，不打开源库；
        // --allow-live-source 时才用 VACUUM INTO 读取运行中的内容。
        try {
            snapshotInto(legacy, tmp, allowLive);
        } catch (Exception e) {
            deleteTempWithSidecars(tmp);
            throw e;
        }
        tempFiles.add(tmp);
        try {
            db.execute("ATTACH DATABASE '" + tmp.toString().replace("'", "''") + "' AS " + alias);
        } catch (Exception e) {
            deleteTempWithSidecars(tmp);
            tempFiles.remove(tmp);
            throw e;
        }
        return tmp + " (源库副本，源目录不写入)";
    }

    private static void deleteTempWithSidecars(Path tmp) {
        for (String suffix : new String[]{"", "-wal", "-shm", "-journal"}) {
            try { Files.deleteIfExists(Path.of(tmp + suffix)); } catch (Exception ignored) { }
        }
    }

    private static boolean tableExists(Database db, String alias, String table) {
        return db.query("SELECT 1 AS n FROM " + alias + ".sqlite_master "
                + "WHERE type = 'table' AND name = :t LIMIT 1")
            .bind("t", table)
            .one(Row.class)
            .isPresent();
    }

    private static long count(Database db, String table) {
        return db.query("SELECT COUNT(*) FROM " + table).one(Long.class).orElse(0L);
    }
}
