package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.storage.contract.FactorArchiveManifest;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.maintenance.FactorArchiver;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.TechRow;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * factor 按年归档：活动库保留最近 keepYears 年，更早年份进只读分区；
 * 读取按年份路由，清单/分区损坏显式失败。
 */
class FactorArchiveTest {

    private static final int Y = MarketTime.today().getYear();   // 2026
    private static final int[] YEARS = {Y - 3, Y - 2, Y - 1, Y};

    private static Database open(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        return Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
    }

    /** 活动库（已 compact 的 v2 行）：四个年份各一只票。 */
    private static Path seedActive(Path dir) throws Exception {
        Path file = dir.resolve("factor.db");
        try (var db = open(file)) {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            var v2 = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
            var rows = new java.util.ArrayList<FactorRow>();
            var tech = new java.util.ArrayList<TechRow>();
            for (int y : YEARS) {
                LocalDate d = LocalDate.of(y, 6, 1);
                rows.add(new FactorRow("600519", d, Map.of("RSI", 50.0 + y % 10), 1));
                tech.add(new TechRow("600519", d, "{\"ma20\":" + (10.0 + y % 10) + "}"));
            }
            v2.upsertFactorsBatch(rows);
            v2.upsertTechBatch(tech);
        }
        return file;
    }

    /** 归档类错误会被 store 包成 DataReadException；断言"原因链里说明白了"。 */
    private static void assertCauseMentions(RuntimeException ex, String keyword) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains(keyword)) return;
        }
        fail("异常原因链里没有 " + keyword + "：" + ex);
    }

    private static long countYear(Database db, String table, int year) {
        return db.query("SELECT COUNT(*) FROM " + table + " WHERE substr(as_of,1,4) = :y")
            .bind("y", String.valueOf(year)).one(Long.class).orElse(-1L);
    }

    private static long count(Database db, String table) {
        return db.query("SELECT COUNT(*) FROM " + table).one(Long.class).orElse(-1L);
    }

    private static PrecomputedFactorStore storeWithArchive(Path dir) throws Exception {
        var db = open(dir.resolve("factor.db"));
        var archive = FactorArchive.at(dir.resolve("factor-archive"), 2);
        return new PrecomputedFactorStore(db, PrecomputedFactorStore.ReadMode.AUTO,
            PrecomputedFactorStore.WriteMode.V2, archive);
    }

    @Test
    void archivesYearsOutsideKeepWindowAndWritesManifest(@TempDir Path dir) throws Exception {
        Path activeFile = seedActive(dir);
        Path archiveDir = dir.resolve("factor-archive");

        var r = FactorArchiver.run(activeFile, archiveDir, 2, Y);

        assertEquals(List.of(Y - 1, Y), r.activeYears());
        assertTrue(Files.isRegularFile(archiveDir.resolve("factor-" + (Y - 3) + ".db")));
        assertTrue(Files.isRegularFile(archiveDir.resolve("factor-" + (Y - 2) + ".db")));
        assertFalse(Files.exists(archiveDir.resolve("factor-" + (Y - 1) + ".db")));
        assertTrue(Files.isRegularFile(archiveDir.resolve(FactorArchive.MANIFEST_FILE)));

        var manifest = FactorArchiveManifest.read(archiveDir.resolve(FactorArchive.MANIFEST_FILE));
        assertEquals(2, manifest.keepYears());
        assertEquals(List.of(Y - 1, Y), manifest.activeYears());
        assertEquals(List.of(Y - 3, Y - 2),
            manifest.partitions().stream().map(FactorArchiveManifest.Partition::year).toList());
        for (var p : manifest.partitions()) {
            assertEquals(1, p.rows(), "每年 1 行因子");
            assertEquals(1, p.techRows(), "每年 1 行技术指标");
            assertEquals(LocalDate.of(p.year(), 6, 1).toString(), p.minDate());
            assertEquals(LocalDate.of(p.year(), 6, 1).toString(), p.maxDate());
        }

        // 活动库只剩最近两年
        try (var db = open(activeFile)) {
            var years = db.query("SELECT DISTINCT substr(as_of,1,4) AS y FROM precomputed_factors_v2 ORDER BY y")
                .list(String.class);
            assertEquals(List.of(String.valueOf(Y - 1), String.valueOf(Y)), years);
        }
    }

    @Test
    void readsRouteAcrossActiveAndArchive(@TempDir Path dir) throws Exception {
        Path activeFile = seedActive(dir);
        FactorArchiver.run(activeFile, dir.resolve("factor-archive"), 2, Y);

        var store = storeWithArchive(dir);
        try {
            // 归档年份
            assertEquals(50.0 + (Y - 3) % 10,
                store.getFactors("600519", LocalDate.of(Y - 3, 6, 1)).get("RSI"));
            assertEquals(1, store.getAllFactorsForDate(LocalDate.of(Y - 3, 6, 1)).size());
            assertEquals(10.0 + (Y - 3) % 10,
                store.getAllTechForDate(LocalDate.of(Y - 3, 6, 1)).get("600519").get("ma20"));
            // 活动年份
            assertEquals(50.0 + Y % 10, store.getFactors("600519", LocalDate.of(Y, 6, 1)).get("RSI"));

            assertEquals(LocalDate.of(Y, 6, 1), store.latestAvailableDate().orElseThrow());
            assertEquals(4, store.availableDates().size(), "四个年份的日期都要在");
            assertEquals(4, store.totalFactorCount(), "活动 2 + 归档 2");
        } finally {
            store.archive().close();
        }
    }

    @Test
    void latestFallsBackToArchiveWhenActiveIsEmpty(@TempDir Path dir) throws Exception {
        Path activeFile = seedActive(dir);
        FactorArchiver.run(activeFile, dir.resolve("factor-archive"), 2, Y);

        // 把活动库清空（模拟"全部年份都已归档"）
        try (var db = open(activeFile)) {
            db.execute("DELETE FROM precomputed_factors_v2");
            db.execute("DELETE FROM tech_indicators_v2");
        }
        var store = storeWithArchive(dir);
        try {
            assertEquals(LocalDate.of(Y - 2, 6, 1), store.latestAvailableDate().orElseThrow());
            assertEquals(2, store.totalFactorCount(), "只剩归档两年");
        } finally {
            store.archive().close();
        }
    }

    @Test
    void rotationIsIdempotent(@TempDir Path dir) throws Exception {
        Path activeFile = seedActive(dir);
        Path archiveDir = dir.resolve("factor-archive");
        var first = FactorArchiver.run(activeFile, archiveDir, 2, Y);
        var second = FactorArchiver.run(activeFile, archiveDir, 2, Y);

        assertEquals(first.partitions().size(), second.partitions().size());
        var m1 = FactorArchiveManifest.read(archiveDir.resolve(FactorArchive.MANIFEST_FILE));
        var rows1 = m1.partitions().stream().map(FactorArchiveManifest.Partition::rows).toList();
        var tech1 = m1.partitions().stream().map(FactorArchiveManifest.Partition::techRows).toList();

        var m2 = FactorArchiveManifest.read(archiveDir.resolve(FactorArchive.MANIFEST_FILE));
        assertEquals(rows1, m2.partitions().stream().map(FactorArchiveManifest.Partition::rows).toList(),
            "重复执行不得重复计数");
        assertEquals(tech1, m2.partitions().stream().map(FactorArchiveManifest.Partition::techRows).toList());

        var store = storeWithArchive(dir);
        try {
            assertEquals(4, store.totalFactorCount(), "幂等后总行数不变");
        } finally {
            store.archive().close();
        }
    }

    @Test
    void archiveFailureKeepsActiveRows(@TempDir Path dir) throws Exception {
        Path activeFile = seedActive(dir);
        Path archiveDir = dir.resolve("factor-archive");
        Files.createDirectories(archiveDir.resolve("factor-" + (Y - 3) + ".db")); // 占位成目录 → move 必失败

        assertThrows(Exception.class,
            () -> FactorArchiver.run(activeFile, archiveDir, 2, Y));

        try (var db = open(activeFile)) {
            long rows = db.query("SELECT COUNT(*) FROM precomputed_factors_v2 "
                    + "WHERE substr(as_of,1,4) = :y")
                .bind("y", String.valueOf(Y - 3)).one(Long.class).orElse(0L);
            assertEquals(1, rows, "归档失败绝不能删活动库数据");
        }

        // 清掉障碍后重跑成功
        Files.delete(archiveDir.resolve("factor-" + (Y - 3) + ".db"));
        var r = FactorArchiver.run(activeFile, archiveDir, 2, Y);
        assertEquals(List.of(Y - 3, Y - 2),
            r.partitions().stream().map(FactorArchiveManifest.Partition::year).toList());
    }

    @Test
    void missingManifestWithPartitionsFails(@TempDir Path dir) throws Exception {
        Path activeFile = seedActive(dir);
        Path archiveDir = dir.resolve("factor-archive");
        FactorArchiver.run(activeFile, archiveDir, 2, Y);
        Files.delete(archiveDir.resolve(FactorArchive.MANIFEST_FILE));

        var store = storeWithArchive(dir);
        try {
            var ex = assertThrows(RuntimeException.class,
                () -> store.getFactors("600519", LocalDate.of(Y - 3, 6, 1)));
            assertCauseMentions(ex, "缺少");
        } finally {
            store.archive().close();
        }
    }

    @Test
    void caliberMismatchFails(@TempDir Path dir) throws Exception {
        Path activeFile = seedActive(dir);
        Path archiveDir = dir.resolve("factor-archive");
        FactorArchiver.run(activeFile, archiveDir, 2, Y);

        var manifest = FactorArchiveManifest.read(archiveDir.resolve(FactorArchive.MANIFEST_FILE));
        var bad = new FactorArchiveManifest(manifest.version(), "stale:amount-wan",
            manifest.keepYears(), manifest.activeYears(), manifest.partitions(), manifest.builtAt());
        bad.writeAtomic(archiveDir.resolve(FactorArchive.MANIFEST_FILE));

        var store = storeWithArchive(dir);
        try {
            var ex = assertThrows(RuntimeException.class,
                () -> store.getFactors("600519", LocalDate.of(Y - 3, 6, 1)));
            assertCauseMentions(ex, "口径");
        } finally {
            store.archive().close();
        }
    }

    @Test
    void missingPartitionFileFails(@TempDir Path dir) throws Exception {
        Path activeFile = seedActive(dir);
        Path archiveDir = dir.resolve("factor-archive");
        FactorArchiver.run(activeFile, archiveDir, 2, Y);
        Files.delete(archiveDir.resolve("factor-" + (Y - 3) + ".db"));

        var store = storeWithArchive(dir);
        try {
            var ex = assertThrows(RuntimeException.class,
                () -> store.getFactors("600519", LocalDate.of(Y - 3, 6, 1)));
            assertCauseMentions(ex, "缺失");
        } finally {
            store.archive().close();
        }
    }

    @Test
    void yearMismatchInManifestFails(@TempDir Path dir) throws Exception {
        Path activeFile = seedActive(dir);
        Path archiveDir = dir.resolve("factor-archive");
        FactorArchiver.run(activeFile, archiveDir, 2, Y);

        var manifest = FactorArchiveManifest.read(archiveDir.resolve(FactorArchive.MANIFEST_FILE));
        var broken = new FactorArchiveManifest(manifest.version(), manifest.caliber(),
            manifest.keepYears(), manifest.activeYears(),
            manifest.partitions().stream()
                .map(p -> p.year() == Y - 3
                    ? new FactorArchiveManifest.Partition(p.year(), p.file(), p.rows(), p.techRows(),
                        p.minDate(), LocalDate.of(Y - 2, 12, 31).toString(), p.formatVersion(), p.builtAt())
                    : p)
                .toList(),
            manifest.builtAt());
        broken.writeAtomic(archiveDir.resolve(FactorArchive.MANIFEST_FILE));

        var store = storeWithArchive(dir);
        try {
            var ex = assertThrows(RuntimeException.class,
                () -> store.getFactors("600519", LocalDate.of(Y - 3, 6, 1)));
            assertCauseMentions(ex, "年份不符");
        } finally {
            store.archive().close();
        }
    }

    @Test
    void corruptPayloadInArchiveFailsLoudly(@TempDir Path dir) throws Exception {
        Path activeFile = seedActive(dir);
        Path archiveDir = dir.resolve("factor-archive");
        FactorArchiver.run(activeFile, archiveDir, 2, Y);

        try (var db = open(archiveDir.resolve("factor-" + (Y - 3) + ".db"))) {
            db.query("UPDATE precomputed_factors_v2 SET payload = :p")
                .bind("p", new byte[]{1, 2, 3}).execute();
        }
        var store = storeWithArchive(dir);
        try {
            var ex = assertThrows(RuntimeException.class,
                () -> store.getFactors("600519", LocalDate.of(Y - 3, 6, 1)),
                "损坏 payload 必须报错，不能当成空");
            assertCauseMentions(ex, "解码");
        } finally {
            store.archive().close();
        }
    }

    @Test
    void purgeLegacyJsonRemovesArchivedYearsOnly(@TempDir Path dir) throws Exception {
        Path activeFile = dir.resolve("factor.db");
        try (var db = open(activeFile)) {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            var both = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.BOTH);
            for (int y : YEARS) {
                var d = LocalDate.of(y, 6, 1);
                both.upsertFactorsBatch(List.of(new FactorRow("600519", d, Map.of("RSI", 50.0), 1)));
                both.upsertTechBatch(List.of(new TechRow("600519", d, "{\"ma20\":11.1}")));
            }
        }
        Path archiveDir = dir.resolve("factor-archive");
        FactorArchiver.run(activeFile, archiveDir, 2, Y, /*purgeLegacyJson=*/ true);

        try (var db = open(activeFile)) {
            for (int y : new int[]{Y - 3, Y - 2}) {
                assertEquals(0, countYear(db, "precomputed_factors", y), y + " 年旧 JSON 应清理");
                assertEquals(0, countYear(db, "precomputed_factors_v2", y), y + " 年 v2 应清理");
                assertEquals(0, countYear(db, "tech_indicators", y), y + " 年技术指标 JSON 应清理");
                assertEquals(0, countYear(db, "tech_indicators_v2", y), y + " 年技术指标 v2 应清理");
            }
            for (int y : new int[]{Y - 1, Y}) {
                assertEquals(1, countYear(db, "precomputed_factors", y), "活动年份 JSON 必须保留");
                assertEquals(1, countYear(db, "precomputed_factors_v2", y));
            }
        }
        Path part3 = archiveDir.resolve("factor-" + (Y - 3) + ".db");
        try (var part = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrlPlain(part3), StoragePaths.SQLITE_USER, ""))) {
            assertEquals(1, count(part, "precomputed_factors_v2"), "分区只存 v2");
            assertEquals(0, count(part, "precomputed_factors"), "分区不复制旧 JSON");
            assertEquals("delete", part.query("PRAGMA journal_mode").one(String.class).orElse(""));
        }
        assertFalse(Files.exists(Path.of(part3 + "-wal")), "归档分区必须自包含（无 -wal）");
        assertFalse(Files.exists(Path.of(part3 + "-shm")), "归档分区必须自包含（无 -shm）");
    }

    @Test
    void purgeDisabledKeepsLegacyJson(@TempDir Path dir) throws Exception {
        Path activeFile = dir.resolve("factor.db");
        try (var db = open(activeFile)) {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            var both = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.BOTH);
            var d = LocalDate.of(Y - 3, 6, 1);
            both.upsertFactorsBatch(List.of(new FactorRow("600519", d, Map.of("RSI", 1.0), 1)));
        }
        FactorArchiver.run(activeFile, dir.resolve("factor-archive"), 2, Y, /*purgeLegacyJson=*/ false);
        try (var db = open(activeFile)) {
            assertEquals(1, countYear(db, "precomputed_factors", Y - 3),
                "关闭清理时旧 JSON 原样保留（单元测试/只搬 v2 的场景）");
        }
    }

    @Test
    void jsonOnlyOldYearFailsBeforeArchiving(@TempDir Path dir) throws Exception {
        Path activeFile = dir.resolve("factor.db");
        try (var db = open(activeFile)) {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            // 活动年份有 v2（让归档能启动），更早年份只有 JSON
            var v2 = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
            v2.upsertFactorsBatch(List.of(new FactorRow("600519",
                LocalDate.of(Y - 1, 6, 1), Map.of("RSI", 1.0), 1)));
            var json = new PrecomputedFactorStore(db);
            json.upsertFactorsBatch(List.of(new FactorRow("600519",
                LocalDate.of(Y - 3, 6, 1), Map.of("RSI", 2.0), 1)));
        }
        var ex = assertThrows(RuntimeException.class,
            () -> FactorArchiver.run(activeFile, dir.resolve("factor-archive"), 2, Y));
        assertTrue(String.valueOf(ex.getMessage()).contains("compact"), String.valueOf(ex.getMessage()));
        try (var db = open(activeFile)) {
            assertEquals(1, countYear(db, "precomputed_factors", Y - 3),
                "失败时不得删除/搬走 JSON-only 年份");
        }
    }

    @Test
    void partitionSizeMismatchFailsFast(@TempDir Path dir) throws Exception {
        Path activeFile = seedActive(dir);
        Path archiveDir = dir.resolve("factor-archive");
        FactorArchiver.run(activeFile, archiveDir, 2, Y);
        try (var out = Files.newOutputStream(archiveDir.resolve("factor-" + (Y - 3) + ".db"),
                java.nio.file.StandardOpenOption.APPEND)) {
            out.write(0);   // 追加 1 字节：大小与清单不符
        }
        var store = storeWithArchive(dir);
        try {
            var ex = assertThrows(RuntimeException.class,
                () -> store.getFactors("600519", LocalDate.of(Y - 3, 6, 1)));
            assertCauseMentions(ex, "大小");
        } finally {
            store.archive().close();
        }
    }

    @Test
    void partitionMtimeChangeIsTolerated(@TempDir Path dir) throws Exception {
        Path activeFile = seedActive(dir);
        Path archiveDir = dir.resolve("factor-archive");
        FactorArchiver.run(activeFile, archiveDir, 2, Y);
        Path part = archiveDir.resolve("factor-" + (Y - 3) + ".db");
        Files.setLastModifiedTime(part, java.nio.file.attribute.FileTime.fromMillis(
            Files.getLastModifiedTime(part).toMillis() + 10_000));

        var store = storeWithArchive(dir);
        try {
            assertEquals(50.0 + (Y - 3) % 10,
                store.getFactors("600519", LocalDate.of(Y - 3, 6, 1)).get("RSI"),
                "mtime 变化（复制/恢复）不应导致读失败，大小一致即可读");
        } finally {
            store.archive().close();
        }
    }
}
