package com.jujin.agent.local.storage.maintenance;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.FactorArchive;
import com.jujin.agent.local.storage.db.PrecomputedFactorStore;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.TechRow;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * agent 可用的因子归档维护：条件满足才执行、dry_run 不写、幂等、失败不删、归档期间加写锁。
 */
class FactorArchiveMaintenanceTest {

    private static final int Y = MarketTime.today().getYear();
    private static final int[] YEARS = {Y - 3, Y - 2, Y - 1, Y};

    private static SymbolSource symbols() {
        return new SymbolSource() {
            @Override public String resolve(String key) { return null; }
            @Override public String resolve(String key, String def) { return def; }
            @Override public String expand(String key) { return key; }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> spec) {
                return spec.defaultValue();
            }
        };
    }

    private static Database factorDb(Path dir) {
        var dbs = new PublicDatabases(symbols(), dir);
        return dbs.db(StoragePaths.DB_FACTOR);
    }

    /** 四个年份各一只票（v2 写），活动年份之外的就是待归档。 */
    private static void seedYears(Path dir, boolean v2) {
        var db = factorDb(dir);
        var store = new PrecomputedFactorStore(db,
            PrecomputedFactorStore.ReadMode.AUTO,
            v2 ? PrecomputedFactorStore.WriteMode.V2 : PrecomputedFactorStore.WriteMode.JSON);
        var factors = new java.util.ArrayList<FactorRow>();
        var tech = new java.util.ArrayList<TechRow>();
        for (int y : YEARS) {
            var d = LocalDate.of(y, 6, 1);
            factors.add(new FactorRow("600519", d, Map.of("RSI", 50.0 + (y % 10)), 1));
            tech.add(new TechRow("600519", d, "{\"ma20\":11.1}"));
        }
        store.upsertFactorsBatch(factors);
        store.upsertTechBatch(tech);
    }

    private static FactorArchiveMaintenance service(Path dir, AtomicBoolean writeBusy,
                                                    AtomicLong freeBytes,
                                                    FactorArchiveMaintenance.ArchiverRunner archiver) {
        return new FactorArchiveMaintenance(new PublicDatabases(symbols(), dir), symbols(), dir,
            dir.resolve(StoragePaths.FACTOR_ARCHIVE_DIR), writeBusy::get,
            p -> freeBytes.get(), archiver, () -> Y, Duration.ZERO);
    }

    @Test
    void dryRunReportsPendingButChangesNothing(@TempDir Path dir) throws Exception {
        seedYears(dir, true);
        var svc = service(dir, new AtomicBoolean(false), new AtomicLong(Long.MAX_VALUE),
            FactorArchiver::run);

        var r = svc.maintain(/*dryRun=*/ true, null, false);

        assertEquals(FactorArchiveMaintenance.Outcome.DRY_RUN, r.outcome(), r.message());
        assertEquals(List.of(Y - 3, Y - 2), r.pendingYears());
        assertTrue(r.message().contains("dry_run"), r.message());
        assertFalse(Files.exists(dir.resolve(StoragePaths.FACTOR_ARCHIVE_DIR).resolve(
            FactorArchive.MANIFEST_FILE)), "dry_run 不得创建清单");
        assertEquals(4, new PrecomputedFactorStore(factorDb(dir)).availableDates().size(),
            "dry_run 不得移动任何数据");
    }

    @Test
    void executesArchiveThenSecondCallIsNoop(@TempDir Path dir) throws Exception {
        seedYears(dir, true);
        var svc = service(dir, new AtomicBoolean(false), new AtomicLong(Long.MAX_VALUE),
            FactorArchiver::run);

        var first = svc.maintain(false, null, false);
        assertEquals(FactorArchiveMaintenance.Outcome.DONE, first.outcome(), first.message());
        assertEquals(List.of(Y - 3, Y - 2), first.archivedYears());

        Path manifest = dir.resolve(StoragePaths.FACTOR_ARCHIVE_DIR).resolve(FactorArchive.MANIFEST_FILE);
        byte[] before = Files.readAllBytes(manifest);
        long mtime = Files.getLastModifiedTime(manifest).toMillis();

        var second = svc.maintain(false, null, false);
        assertEquals(FactorArchiveMaintenance.Outcome.NOOP, second.outcome(), second.message());
        assertTrue(second.message().contains("无需归档"), second.message());
        assertArrayEquals(before, Files.readAllBytes(manifest), "no-op 不得重写清单");
        assertEquals(mtime, Files.getLastModifiedTime(manifest).toMillis());

        var activeStore = new PrecomputedFactorStore(factorDb(dir));
        assertEquals(2, activeStore.availableDates().size(), "活动库只剩保留年份");
        assertEquals(2, activeStore.totalFactorCount());
    }

    @Test
    void crossYearReadsWorkAfterArchive(@TempDir Path dir) throws Exception {
        seedYears(dir, true);
        var svc = service(dir, new AtomicBoolean(false), new AtomicLong(Long.MAX_VALUE),
            FactorArchiver::run);
        assertEquals(FactorArchiveMaintenance.Outcome.DONE, svc.maintain(false, null, false).outcome());

        var db = factorDb(dir);
        try (var archive = FactorArchive.at(dir.resolve(StoragePaths.FACTOR_ARCHIVE_DIR), 2)) {
            var store = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.JSON, archive);
            var oldDate = LocalDate.of(Y - 3, 6, 1);
            assertEquals(50.0 + (Y - 3) % 10, store.getFactors("600519", oldDate).get("RSI"), 0.0);
            assertEquals(1, store.getAllFactorsForDate(oldDate).size());
            assertEquals(11.1, store.getAllTechForDate(oldDate).get("600519").get("ma20"), 0.0);
            assertEquals(50.0 + Y % 10, store.getFactors("600519", LocalDate.of(Y, 6, 1)).get("RSI"), 0.0);
            assertEquals(4, store.availableDates().size());
        }
    }

    /** 归档完成后，已存在的 store/archive 实例必须按 manifest mtime 重新加载并读到归档年份。 */
    @Test
    void storeReloadsManifestAfterArchive(@TempDir Path dir) throws Exception {
        seedYears(dir, true);
        var archive = FactorArchive.at(dir.resolve(StoragePaths.FACTOR_ARCHIVE_DIR), 2);
        var store = new PrecomputedFactorStore(factorDb(dir),
            PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.JSON, archive);
        var oldDate = LocalDate.of(Y - 3, 6, 1);
        // 归档前：数据在活动库（active-first），同时让 archive 先缓存一份"空清单"
        assertEquals(50.0 + (Y - 3) % 10, store.getFactors("600519", oldDate).get("RSI"), 0.0);
        assertTrue(archive.manifest().partitions().isEmpty(), "归档前没有分区");

        var svc = service(dir, new AtomicBoolean(false), new AtomicLong(Long.MAX_VALUE),
            FactorArchiver::run);
        assertEquals(FactorArchiveMaintenance.Outcome.DONE, svc.maintain(false, null, false).outcome());

        assertEquals(50.0 + (Y - 3) % 10, store.getFactors("600519", oldDate).get("RSI"), 0.0,
            "同一 store 实例应在 manifest 变化后重新加载并读到归档分区");
        archive.close();
    }

    @Test
    void precomputeRunningIsNoop(@TempDir Path dir) throws Exception {
        seedYears(dir, true);
        var svc = service(dir, new AtomicBoolean(false), new AtomicLong(Long.MAX_VALUE),
            FactorArchiver::run);
        var r = svc.maintain(false, null, /*precomputeRunning=*/ true);
        assertEquals(FactorArchiveMaintenance.Outcome.NOOP, r.outcome(), r.message());
        assertTrue(r.message().contains("预计算"), r.message());
        assertFalse(Files.exists(dir.resolve(StoragePaths.FACTOR_ARCHIVE_DIR).resolve(
            FactorArchive.MANIFEST_FILE)));
    }

    @Test
    void writeBusyIsNoop(@TempDir Path dir) throws Exception {
        seedYears(dir, true);
        var busy = new AtomicBoolean(true);
        var svc = service(dir, busy, new AtomicLong(Long.MAX_VALUE), FactorArchiver::run);
        var r = svc.maintain(false, null, false);
        assertEquals(FactorArchiveMaintenance.Outcome.NOOP, r.outcome(), r.message());
        assertTrue(r.message().contains("写入"), r.message());
        assertFalse(Files.exists(dir.resolve(StoragePaths.FACTOR_ARCHIVE_DIR).resolve(
            FactorArchive.MANIFEST_FILE)));
    }

    @Test
    void lowDiskIsFailedAndLeavesData(@TempDir Path dir) throws Exception {
        seedYears(dir, true);
        var svc = service(dir, new AtomicBoolean(false), new AtomicLong(1024),
            FactorArchiver::run);
        var r = svc.maintain(false, null, false);
        assertEquals(FactorArchiveMaintenance.Outcome.FAILED, r.outcome(), r.message());
        assertTrue(r.message().contains("磁盘"), r.message());
        assertEquals(4, new PrecomputedFactorStore(factorDb(dir)).availableDates().size());
    }

    @Test
    void corruptManifestIsFailedAndLeavesData(@TempDir Path dir) throws Exception {
        seedYears(dir, true);
        Path archiveDir = dir.resolve(StoragePaths.FACTOR_ARCHIVE_DIR);
        Files.createDirectories(archiveDir);
        Files.writeString(archiveDir.resolve(FactorArchive.MANIFEST_FILE), "{not-json");
        var svc = service(dir, new AtomicBoolean(false), new AtomicLong(Long.MAX_VALUE),
            FactorArchiver::run);

        var r = svc.maintain(false, null, false);
        assertEquals(FactorArchiveMaintenance.Outcome.FAILED, r.outcome(), r.message());
        assertTrue(r.message().contains("损坏") || r.message().contains("清单"), r.message());
        assertEquals(4, new PrecomputedFactorStore(factorDb(dir)).availableDates().size(),
            "清单坏了不得动数据");
    }

    @Test
    void jsonOnlyOldYearRequiresCompact(@TempDir Path dir) throws Exception {
        // 活动年份有 v2，更早年份只有 JSON
        var db = factorDb(dir);
        var v2 = new PrecomputedFactorStore(db,
            PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
        v2.upsertFactorsBatch(List.of(new FactorRow("600519",
            LocalDate.of(Y - 1, 6, 1), Map.of("RSI", 1.0), 1)));
        var json = new PrecomputedFactorStore(db);
        json.upsertFactorsBatch(List.of(new FactorRow("600519",
            LocalDate.of(Y - 3, 6, 1), Map.of("RSI", 2.0), 1)));

        var svc = service(dir, new AtomicBoolean(false), new AtomicLong(Long.MAX_VALUE),
            FactorArchiver::run);
        var r = svc.maintain(false, null, false);
        assertEquals(FactorArchiveMaintenance.Outcome.FAILED, r.outcome(), r.message());
        assertTrue(r.message().contains("compact"), r.message());
    }

    @Test
    void noV2AtAllRequiresCompact(@TempDir Path dir) throws Exception {
        seedYears(dir, false);   // 只有旧 JSON
        var svc = service(dir, new AtomicBoolean(false), new AtomicLong(Long.MAX_VALUE),
            FactorArchiver::run);
        var r = svc.maintain(false, null, false);
        assertEquals(FactorArchiveMaintenance.Outcome.FAILED, r.outcome(), r.message());
        assertTrue(r.message().contains("compact"), r.message());
    }

    @Test
    void vacuumFailureAfterArchiveIsPartialAndNotRepeated(@TempDir Path dir) throws Exception {
        seedYears(dir, true);
        // 真归档后再抛错，模拟 VACUUM 被外部读事务挡住
        FactorArchiveMaintenance.ArchiverRunner flaky = (a, b, c, d, e, f) -> {
            FactorArchiver.run(a, b, c, d, e, f);
            throw new IllegalStateException("模拟 VACUUM 失败");
        };
        var svc = service(dir, new AtomicBoolean(false), new AtomicLong(Long.MAX_VALUE), flaky);

        var r = svc.maintain(false, null, false);
        assertEquals(FactorArchiveMaintenance.Outcome.PARTIAL, r.outcome(), r.message());
        assertTrue(r.message().contains("再次调用会 no-op"), r.message());

        var second = svc.maintain(false, null, false);
        assertEquals(FactorArchiveMaintenance.Outcome.NOOP, second.outcome(), second.message());
    }

    @Test
    void archiveHoldsWriteLockAndBlocksStoreReads(@TempDir Path dir) throws Exception {
        seedYears(dir, true);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        FactorArchiveMaintenance.ArchiverRunner blocking = (a, b, c, d, e, f) -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return new FactorArchiver.Result(c, FactorArchiver.activeYears(d, c),
                List.of(), List.of(), 0, 0);
        };
        var svc = service(dir, new AtomicBoolean(false), new AtomicLong(Long.MAX_VALUE), blocking);
        var store = new PrecomputedFactorStore(factorDb(dir));

        var exec = Executors.newSingleThreadExecutor();
        try {
            var maintenanceFuture = exec.submit(() -> svc.maintain(false, null, false));
            assertTrue(entered.await(5, TimeUnit.SECONDS), "归档应已进入写锁");

            var readFuture = exec.submit(() -> store.getFactors("600519", LocalDate.of(Y, 6, 1)));
            assertThrows(TimeoutException.class, () -> readFuture.get(300, TimeUnit.MILLISECONDS),
                "归档期间 store 读必须等待写锁");

            release.countDown();
            assertEquals(FactorArchiveMaintenance.Outcome.DONE,
                maintenanceFuture.get(10, TimeUnit.SECONDS).outcome());
            assertEquals(50.0 + Y % 10, readFuture.get(10, TimeUnit.SECONDS).get("RSI"), 0.0);
        } finally {
            release.countDown();
            exec.shutdownNow();
        }
    }
}
