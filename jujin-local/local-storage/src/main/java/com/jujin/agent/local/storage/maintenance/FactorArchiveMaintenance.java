package com.jujin.agent.local.storage.maintenance;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.FactorArchive;
import com.jujin.agent.storage.contract.FactorArchiveManifest;
import com.jujin.agent.local.storage.db.FactorStoreAccess;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.agent.storage.port.WriteGate;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.ToLongFunction;

/**
 * 因子年度归档的**agent 可用维护入口**（幂等、条件满足才迁移）。
 *
 * <p>与 {@code scripts/archive-factor-db.sh}（离线副本）互补：本类面向**运行中的应用**，
 * 直接在同一活动库上归档，不做文件 copy/swap；归档期间持有
 * {@link FactorStoreAccess} 写锁，store 的读写全部等待。
 *
 * <p>安全顺序复用 {@link FactorArchiver}：临时分区 → 校验 → manifest 原子写 → 删除活动行
 * → VACUUM。任何一步失败都不删活动行；失败后若数据其实已归档，返回值会说明
 * "再次调用会 no-op、空间可用手工 VACUUM 回收"。
 *
 * <p>条件不满足时一律**不改数据**并说明原因：只有 JSON 没 v2（先 compact）、
 * 预计算运行中、因子写入进行中、磁盘不足、归档清单/分区损坏、没有早于保留窗口的年份。
 */
public class FactorArchiveMaintenance implements com.jujin.agent.storage.maintenance.FactorArchiveMaintenancePort {

    private static final Logger LOG = LoggerFactory.getLogger(FactorArchiveMaintenance.class);

    /** 至少预留的额外空间（一个年度分区量级）。 */
    static final long DISK_RESERVE_BYTES = 1024L * 1024 * 1024;

    public enum Outcome {
        /** 条件不满足/无需动作，未修改任何数据。 */
        NOOP,
        /** dry_run：只报告会做什么。 */
        DRY_RUN,
        /** 已完成归档/清理/VACUUM。 */
        DONE,
        /** 失败且未修改数据（或无法确认）。 */
        FAILED,
        /** 数据已归档但收尾（如 VACUUM）失败；再次调用会 no-op。 */
        PARTIAL
    }

    /** 归档报告（工具直接渲染）。 */
    public record Report(Outcome outcome, boolean dryRun, int keepYears,
                         List<Integer> activeYears, List<Integer> pendingYears,
                         List<Integer> archivedYears, long activeRowsBefore, long activeRowsAfter,
                         long archiveBytes, String message) {
        public boolean failed() {
            return outcome == Outcome.FAILED;
        }
    }

    /** 归档执行器（测试可注入 fake）。 */
    @FunctionalInterface
    public interface ArchiverRunner {
        FactorArchiver.Result run(Path activeDbFile, Path archiveDir, int keepYears, int currentYear,
                                  boolean purgeLegacyJson, boolean vacuum) throws Exception;
    }

    private final PublicDatabases dbs;
    private final SymbolSource symbols;
    private final Path dataDir;
    private final Path archiveDir;
    private final BooleanSupplier writeBusy;
    private final ToLongFunction<Path> usableSpace;
    private final ArchiverRunner archiver;
    private final IntSupplier currentYear;
    private final Duration writeBusyWait;

    @Inject
    public FactorArchiveMaintenance(PublicDatabases dbs, SymbolSource symbols) {
        this(dbs, symbols, StoragePaths.data(), StoragePaths.data().resolve(StoragePaths.FACTOR_ARCHIVE_DIR),
            () -> WriteGate.shared().isWriteInProgress(),
            FactorArchiveMaintenance::defaultUsableSpace,
            FactorArchiver::run,
            () -> MarketTime.today().getYear(),
            Duration.ofSeconds(2));
    }

    /** 测试/工具构造：磁盘/写入状态/年份都可注入。 */
    public FactorArchiveMaintenance(PublicDatabases dbs, SymbolSource symbols, Path dataDir,
                                    Path archiveDir, BooleanSupplier writeBusy,
                                    ToLongFunction<Path> usableSpace, ArchiverRunner archiver,
                                    IntSupplier currentYear, Duration writeBusyWait) {
        this.dbs = dbs;
        this.symbols = symbols;
        this.dataDir = dataDir;
        this.archiveDir = archiveDir;
        this.writeBusy = writeBusy;
        this.usableSpace = usableSpace;
        this.archiver = archiver;
        this.currentYear = currentYear;
        this.writeBusyWait = writeBusyWait == null ? Duration.ZERO : writeBusyWait;
    }

    /**
     * 检查并（dry_run=false 时）执行归档。
     *
     * @param dryRun             true = 只检查，不写任何数据（默认由工具层保证）
     * @param keepYearsOverride  可选；为空时读 {@code factor.archive.keep-years}
     * @param precomputeRunning  {@code FactorPrecomputeService.isRunning()}（由能力层传入，storage 不依赖 quant）
     */
    public Report maintain(boolean dryRun, Integer keepYearsOverride, boolean precomputeRunning) {
        int keepYears = keepYears(keepYearsOverride);
        Path activeDbFile = dataDir.resolve(StoragePaths.DB_FACTOR);
        try {
            // 已有归档维护持有因子库写锁时，本次直接放弃：再进来只会排队等锁，
            // 而调用方（工具/定时任务）应当拿到"正在维护"而不是长时间阻塞。
            if (FactorStoreAccess.isMaintenanceRunning()) {
                return report(Outcome.NOOP, dryRun, keepYears, List.of(), List.of(), List.of(),
                    0, 0, archiveBytes(),
                    "维持现状：因子库归档维护正在进行，稍后再试。");
            }
            Database db = dbs.db(StoragePaths.DB_FACTOR);
            long v2Rows = count(db, "precomputed_factors_v2") + count(db, "tech_indicators_v2");
            long jsonRows = count(db, "precomputed_factors") + count(db, "tech_indicators");
            if (v2Rows == 0 && jsonRows > 0) {
                return report(Outcome.FAILED, dryRun, keepYears, List.of(), List.of(), List.of(),
                    jsonRows, jsonRows, archiveBytes(),
                    "活动库只有旧 JSON、没有 v2：归档无法搬运这些年份。请先执行 compact"
                        + "（FactorCompactTool 或 scripts/compact-factor-db.sh），再重试。");
            }

            int year = currentYear.getAsInt();
            List<Integer> activeYears = FactorArchiver.activeYears(year, keepYears);
            int oldestActive = activeYears.get(0);

            var jsonOnly = jsonOnlyOldYears(db, oldestActive);
            if (!jsonOnly.isEmpty()) {
                return report(Outcome.FAILED, dryRun, keepYears, activeYears, List.of(), List.of(),
                    v2Rows + jsonRows, v2Rows + jsonRows, archiveBytes(),
                    "活动库旧年份只有旧 JSON、没有 v2：" + jsonOnly
                        + "。归档搬不动它们，请先 compact 再重试。");
            }

            List<Integer> pending = pendingYears(db, oldestActive);
            if (pending.isEmpty()) {
                return report(Outcome.NOOP, dryRun, keepYears, activeYears, List.of(), List.of(),
                    v2Rows + jsonRows, v2Rows + jsonRows, archiveBytes(),
                    "无需归档：活动库只包含保留年份 " + activeYears + "（没有更早年份的数据）。");
            }

            if (precomputeRunning) {
                return report(Outcome.NOOP, dryRun, keepYears, activeYears, pending, List.of(),
                    v2Rows + jsonRows, v2Rows + jsonRows, archiveBytes(),
                    "维持现状：因子预计算正在运行（会写活动库），稍后再试。");
            }
            if (waitForWritesIdle()) {
                return report(Outcome.NOOP, dryRun, keepYears, activeYears, pending, List.of(),
                    v2Rows + jsonRows, v2Rows + jsonRows, archiveBytes(),
                    "维持现状：因子库正在写入（WriteGate 忙，排队 "
                        + WriteGate.shared().queuedWriters() + " 个写者），稍后再试。");
            }

            long activeBytes = fileSize(activeDbFile);
            long free = usableSpace.applyAsLong(dataDir);
            long required = (activeBytes < 0 ? 0 : activeBytes) + DISK_RESERVE_BYTES;
            if (free > 0 && free < required) {
                return report(Outcome.FAILED, dryRun, keepYears, activeYears, pending, List.of(),
                    v2Rows + jsonRows, v2Rows + jsonRows, archiveBytes(),
                    "磁盘空间不足：归档/VACUUM 预计需要至少 " + mb(required) + "，当前可用 "
                        + mb(free) + "。未执行，维持现状。");
            }

            try (var probe = FactorArchive.at(archiveDir, keepYears)) {
                probe.manifest();   // 损坏/缺清单会显式抛错
            } catch (RuntimeException e) {
                return report(Outcome.FAILED, dryRun, keepYears, activeYears, pending, List.of(),
                    v2Rows + jsonRows, v2Rows + jsonRows, archiveBytes(),
                    "归档目录/清单损坏，未执行：" + e.getMessage());
            }

            if (dryRun) {
                return report(Outcome.DRY_RUN, true, keepYears, activeYears, pending, List.of(),
                    v2Rows + jsonRows, v2Rows + jsonRows, archiveBytes(),
                    "dry_run：将归档 " + pending + "，保留活动年份 " + activeYears
                        + "；会删除活动库这些年份的 JSON+v2 行并 VACUUM（预计需 "
                        + mb(required) + " 余量）。确认后以 dry_run=false 执行。");
            }

            long rowsBefore = v2Rows + jsonRows;
            try {
                FactorArchiver.Result result = FactorStoreAccess.write(() -> {
                    try {
                        return archiver.run(activeDbFile, archiveDir, keepYears, year, true, true);
                    } catch (Exception e) {
                        throw new IllegalStateException(e.getMessage(), e);
                    }
                });
                long rowsAfter = activeRows(db);
                return report(Outcome.DONE, false, keepYears, activeYears, List.of(),
                    result.archivedYears(), rowsBefore, rowsAfter, archiveBytes(),
                    "归档完成：本次归档 " + result.archivedYears() + "，保留活动年份 " + activeYears
                        + "；活动行 " + rowsBefore + " → " + rowsAfter
                        + "，归档分区合计 " + mb(archiveBytes()) + "。");
            } catch (RuntimeException e) {
                // 数据可能已经归档（例如 VACUUM 被外部读事务挡住）——如实区分，不能谎报"失败未改"
                var remaining = pendingYears(db, oldestActive);
                long rowsNow = activeRows(db);
                if (remaining.isEmpty()) {
                    return report(Outcome.PARTIAL, false, keepYears, activeYears, List.of(),
                        pending, rowsBefore, rowsNow, archiveBytes(),
                        "数据已归档，但收尾失败（可能 VACUUM）：" + e.getMessage()
                            + "。再次调用会 no-op（不会重复归档）；如需回收活动库空间，可在空闲时段手工 VACUUM。");
                }
                return report(Outcome.FAILED, false, keepYears, activeYears, remaining, List.of(),
                    rowsBefore, rowsNow, archiveBytes(),
                    "归档失败，活动库数据未删除：" + e.getMessage() + "。维持现状，可稍后重试。");
            }
        } catch (RuntimeException e) {
            LOG.warn("[factor-archive] 维护检查失败: {}", e.getMessage(), e);
            return report(Outcome.FAILED, dryRun, keepYears, List.of(), List.of(), List.of(),
                -1, -1, -1, "无法检查因子库：" + e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════
    // 条件检查
    // ═══════════════════════════════════════════════════════════

    /** 写闸忙时短暂等待（不插队）；等待窗口过后仍忙 → true（调用方 no-op）。 */
    private boolean waitForWritesIdle() {
        long deadline = System.nanoTime() + writeBusyWait.toNanos();
        while (writeBusy.getAsBoolean()) {
            if (System.nanoTime() >= deadline) return true;
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return true;
            }
        }
        return false;
    }

    private List<Integer> pendingYears(Database db, int oldestActive) {
        var pending = new TreeSet<Integer>();
        for (int year : yearsWithData(db)) {
            if (year >= oldestActive) continue;
            if (rowsInYear(db, year) > 0) pending.add(year);
        }
        return List.copyOf(pending);
    }

    private List<Integer> jsonOnlyOldYears(Database db, int oldestActive) {
        var only = new ArrayList<Integer>();
        for (int year : yearsWithData(db)) {
            if (year >= oldestActive) continue;
            long json = countYear(db, "precomputed_factors", year)
                + countYear(db, "tech_indicators", year);
            long v2 = countYear(db, "precomputed_factors_v2", year)
                + countYear(db, "tech_indicators_v2", year);
            if (json > 0 && v2 == 0) only.add(year);
        }
        return only;
    }

    private static TreeSet<Integer> yearsWithData(Database db) {
        var years = new TreeSet<Integer>();
        for (String table : List.of("precomputed_factors_v2", "tech_indicators_v2",
                "precomputed_factors", "tech_indicators")) {
            for (String y : db.query("SELECT DISTINCT substr(as_of,1,4) AS y FROM " + table
                    + " ORDER BY y").list(String.class)) {
                if (y != null && !y.isBlank()) years.add(Integer.parseInt(y));
            }
        }
        return years;
    }

    private static long rowsInYear(Database db, int year) {
        return countYear(db, "precomputed_factors_v2", year)
            + countYear(db, "tech_indicators_v2", year)
            + countYear(db, "precomputed_factors", year)
            + countYear(db, "tech_indicators", year);
    }

    private static long activeRows(Database db) {
        return count(db, "precomputed_factors_v2") + count(db, "tech_indicators_v2")
            + count(db, "precomputed_factors") + count(db, "tech_indicators");
    }

    private static long countYear(Database db, String table, int year) {
        try {
            return db.query("SELECT COUNT(*) FROM " + table + " WHERE as_of >= :lo AND as_of < :hi")
                .bind("lo", year + "-01-01").bind("hi", (year + 1) + "-01-01")
                .one(Long.class).orElse(0L);
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    private static long count(Database db, String table) {
        try {
            return db.query("SELECT COUNT(*) FROM " + table).one(Long.class).orElse(0L);
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    private long archiveBytes() {
        try (var archive = FactorArchive.at(archiveDir, keepYears(null))) {
            long total = 0;
            for (var p : archive.manifest().partitions()) {
                total += fileSize(archiveDir.resolve(p.file()));
            }
            return total;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private static long fileSize(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.size(file) : -1;
        } catch (IOException e) {
            return -1;
        }
    }

    private static long defaultUsableSpace(Path dir) {
        try {
            return Files.getFileStore(dir).getUsableSpace();
        } catch (IOException e) {
            return -1;   // 无法判断 → 跳过磁盘检查（不要因为 stat 失败阻止维护）
        }
    }

    private int keepYears(Integer override) {
        if (override != null && override >= 1) return override;
        if (override != null) LOG.warn("keep_years={} 非法（需 >=1），按配置处理", override);
        String raw = symbols == null ? null : symbols.resolve("factor.archive.keep-years", "2");
        if (raw == null || raw.isBlank()) return 2;
        try {
            int v = Integer.parseInt(raw.strip());
            return v >= 1 ? v : 2;
        } catch (NumberFormatException e) {
            return 2;
        }
    }

    private static String mb(long bytes) {
        if (bytes < 0) return "未知";
        return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0);
    }

    private static Report report(Outcome outcome, boolean dryRun, int keepYears,
                                 List<Integer> activeYears, List<Integer> pending,
                                 List<Integer> archived, long rowsBefore, long rowsAfter,
                                 long archiveBytes, String message) {
        return new Report(outcome, dryRun, keepYears, activeYears, pending, archived,
            rowsBefore, rowsAfter, archiveBytes, message);
    }

    @Override
    public com.jujin.agent.storage.maintenance.FactorArchiveMaintenancePort.Report maintainForPort(
            boolean dryRun, Integer keepYearsOverride, boolean precomputeRunning) {
        var r = maintain(dryRun, keepYearsOverride, precomputeRunning);
        return new com.jujin.agent.storage.maintenance.FactorArchiveMaintenancePort.Report(
            com.jujin.agent.storage.maintenance.FactorArchiveMaintenancePort.Outcome.valueOf(r.outcome().name()),
            r.dryRun(), r.keepYears(), r.activeYears(), r.pendingYears(), r.archivedYears(),
            r.activeRowsBefore(), r.activeRowsAfter(), r.archiveBytes(), r.message());
    }
}
