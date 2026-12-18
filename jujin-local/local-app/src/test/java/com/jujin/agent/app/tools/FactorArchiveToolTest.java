package com.jujin.agent.app.tools;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.FactorArchive;
import com.jujin.agent.storage.contract.FactorArchiveManifest;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.TechRow;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 归档工具：副本上 compact+archive 后分区/清单正确；未 compact 明确失败。 */
class FactorArchiveToolTest {

    private static final int Y = MarketTime.today().getYear();
    private static final int[] YEARS = {Y - 3, Y - 2, Y - 1, Y};

    private static Database open(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        return Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
    }

    private static Path seedBoth(Path dir) throws Exception {
        Path file = dir.resolve("factor.db");
        try (var db = open(file)) {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            var store = new com.jujin.agent.local.storage.db.PrecomputedFactorStore(db,
                com.jujin.agent.local.storage.db.PrecomputedFactorStore.ReadMode.AUTO,
                com.jujin.agent.local.storage.db.PrecomputedFactorStore.WriteMode.BOTH);
            var factors = new ArrayList<FactorRow>();
            var tech = new ArrayList<TechRow>();
            for (int y : YEARS) {
                var d = LocalDate.of(y, 6, 1);
                factors.add(new FactorRow("600519", d, Map.of("RSI", 50.0), 1));
                tech.add(new TechRow("600519", d, "{\"ma20\":11.1}"));
            }
            store.upsertFactorsBatch(factors);
            store.upsertTechBatch(tech);
        }
        return file;
    }

    private static long countYear(Database db, String table, int year) {
        return db.query("SELECT COUNT(*) FROM " + table + " WHERE substr(as_of,1,4) = :y")
            .bind("y", String.valueOf(year)).one(Long.class).orElse(-1L);
    }

    private static Path seed(Path dir, boolean v2) throws Exception {
        Path file = dir.resolve("factor.db");
        try (var db = open(file)) {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            var store = new com.jujin.agent.local.storage.db.PrecomputedFactorStore(db,
                com.jujin.agent.local.storage.db.PrecomputedFactorStore.ReadMode.AUTO,
                v2 ? com.jujin.agent.local.storage.db.PrecomputedFactorStore.WriteMode.V2
                   : com.jujin.agent.local.storage.db.PrecomputedFactorStore.WriteMode.JSON);
            var factors = new ArrayList<FactorRow>();
            var tech = new ArrayList<TechRow>();
            for (int y : YEARS) {
                var d = LocalDate.of(y, 6, 1);
                factors.add(new FactorRow("600519", d, Map.of("RSI", 50.0), 1));
                tech.add(new TechRow("600519", d, "{\"ma20\":11.1}"));
            }
            store.upsertFactorsBatch(factors);
            store.upsertTechBatch(tech);
        }
        return file;
    }

    @Test
    void archivesOnCopyAndVerifies(@TempDir Path dir) throws Exception {
        Path db = seed(dir, true);
        Path archiveDir = dir.resolve("factor-archive");

        var report = FactorArchiveTool.run(db, archiveDir, 2, true);

        assertEquals(List.of(Y - 1, Y), report.activeYears());
        assertEquals(List.of(Y - 3, Y - 2), report.archivedYears());
        assertTrue(report.verified());
        var manifest = FactorArchiveManifest.read(archiveDir.resolve(FactorArchive.MANIFEST_FILE));
        assertEquals(2, manifest.partitions().size());
        for (var p : manifest.partitions()) {
            assertEquals(1, p.rows());
            assertEquals(1, p.techRows());
            assertEquals(LocalDate.of(p.year(), 6, 1).toString(), p.minDate());
        }
        try (var check = open(db)) {
            assertEquals(List.of(String.valueOf(Y - 1), String.valueOf(Y)),
                check.query("SELECT DISTINCT substr(as_of,1,4) AS y FROM precomputed_factors_v2 ORDER BY y")
                    .list(String.class));
        }
    }

    @Test
    void archivePurgesArchivedJsonRowsFromActiveDb(@TempDir Path dir) throws Exception {
        Path db = seedBoth(dir);
        Path archiveDir = dir.resolve("factor-archive");
        FactorArchiveTool.run(db, archiveDir, 2, true);

        try (var check = open(db)) {
            for (int y : new int[]{Y - 3, Y - 2}) {
                assertEquals(0, countYear(check, "precomputed_factors", y), y + " 年 JSON 应清理");
                assertEquals(0, countYear(check, "precomputed_factors_v2", y), y + " 年 v2 应清理");
            }
            assertEquals(1, countYear(check, "precomputed_factors", Y - 1),
                "活动年份 JSON 保留");
        }
    }

    @Test
    void refusesUncompactedDatabase(@TempDir Path dir) throws Exception {
        Path db = seed(dir, false);   // 只有旧 JSON 行
        var ex = assertThrows(RuntimeException.class,
            () -> FactorArchiveTool.run(db, dir.resolve("factor-archive"), 2, true));
        assertTrue(String.valueOf(ex.getMessage()).contains("compact"), String.valueOf(ex.getMessage()));
        assertFalse(Files.exists(dir.resolve("factor-archive").resolve(FactorArchive.MANIFEST_FILE)),
            "失败时不得写清单");
    }
}
