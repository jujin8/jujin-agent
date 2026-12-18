package com.jujin.agent.local.storage.maintenance;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.FactorArchive;
import com.jujin.agent.storage.contract.FactorArchiveManifest;
import com.jujin.agent.storage.contract.FactorCompactCodec;
import com.jujin.agent.local.storage.db.FactorKeyCatalog;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.Row;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

/**
 * factor 归档的工具入口（供 app CLI / 脚本调用）：跑轮转 + 可选校验。
 *
 * <p>**只在副本上运行**：真实数据根的活动库正被 app 使用，归档会删活动行。
 * 复制 → compact → archive → verify 的顺序由 {@code scripts/archive-factor-db.sh} 保证。
 */
public final class FactorArchiveMigration {

    private FactorArchiveMigration() {}

    public record Report(int keepYears, List<Integer> activeYears, List<Integer> archivedYears,
                         List<FactorArchiveManifest.Partition> partitions, long archiveBytes,
                         boolean verified) {}

    /**
     * @param dbPath     已 compact（含 v2 行）的 factor.db 副本
     * @param archiveDir 归档目录（<data>/factor-archive）
     * @param keepYears  活动库保留年份数（含当前年）
     * @param verify     是否逐分区复核行数/日期/样本解码
     */
    public static Report run(Path dbPath, Path archiveDir, int keepYears, boolean verify)
            throws IOException {
        if (!Files.isRegularFile(dbPath)) {
            throw new IllegalArgumentException("factor.db 不存在: " + dbPath);
        }
        int currentYear = MarketTime.today().getYear();
        System.out.println("== FactorArchiveMigration: " + dbPath);
        System.out.println("   归档目录: " + archiveDir + "，keepYears=" + keepYears
            + "，当前年=" + currentYear);

        long activeBytesBefore = Files.size(dbPath);
        var result = FactorArchiver.run(dbPath, archiveDir, keepYears, currentYear);
        long activeBytesAfter = Files.size(dbPath);

        long bytes = 0;
        for (var p : result.partitions()) {
            Path f = archiveDir.resolve(p.file());
            if (Files.isRegularFile(f)) bytes += Files.size(f);
            System.out.printf("   %d 年: %s  因子 %d 行 / 技术指标 %d 行  %s..%s  %.1f MB%n",
                p.year(), p.file(), p.rows(), p.techRows(), p.minDate(), p.maxDate(),
                Files.isRegularFile(f) ? Files.size(f) / 1024.0 / 1024.0 : 0.0);
        }

        if (verify) {
            verify(archiveDir, result.partitions());
        }
        System.out.println("== 完成：活动年份 " + result.activeYears()
            + "，本次归档 " + result.archivedYears()
            + "，分区合计 " + bytes + " 字节");
        System.out.println("== 活动库文件：" + activeBytesBefore + " → " + activeBytesAfter
            + " 字节" + (activeBytesAfter < activeBytesBefore
                ? "（缩小 " + (activeBytesBefore - activeBytesAfter) + "）" : "（未缩小）"));
        return new Report(result.keepYears(), result.activeYears(), result.archivedYears(),
            result.partitions(), bytes, verify);
    }

    /** 逐分区复核：清单 vs 文件行数/日期，抽样 payload 解码，年份与编码版本一致。 */
    public static void verify(Path archiveDir, List<FactorArchiveManifest.Partition> expected) {
        System.out.println("== 校验归档分区");
        var manifest = FactorArchiveManifest.read(archiveDir.resolve(FactorArchive.MANIFEST_FILE));
        for (var p : manifest.partitions()) {
            Path file = archiveDir.resolve(p.file());
            if (!Files.isRegularFile(file)) {
                throw new IllegalStateException("分区文件缺失: " + file);
            }
            try (var db = openArchive(file)) {
                long rows = count(db, "precomputed_factors_v2");
                long tech = count(db, "tech_indicators_v2");
                if (rows != p.rows() || tech != p.techRows()) {
                    throw new IllegalStateException("分区行数与清单不符: " + p.file()
                        + "（清单 " + p.rows() + "/" + p.techRows() + "，实际 " + rows + "/" + tech + "）");
                }
                var minMax = minMax(db);
                if (!java.util.Objects.equals(minMax[0], p.minDate())
                    || !java.util.Objects.equals(minMax[1], p.maxDate())) {
                    throw new IllegalStateException("分区日期范围与清单不符: " + p.file());
                }
                Integer fmt = db.query("SELECT MAX(format_version) AS v FROM precomputed_factors_v2")
                    .one(Row.class).map(r -> r.asInt("v")).orElse(null);
                if (fmt != null && fmt != FactorCompactCodec.FORMAT_VERSION) {
                    throw new IllegalStateException("分区编码版本不符: " + p.file() + " = " + fmt);
                }
                verifySamples(db, p);
                System.out.printf("   ✓ %d 年 %s：%d 行 / %d 行技术指标%n",
                    p.year(), p.file(), rows, tech);
            }
        }
        if (expected != null) {
            var years = expected.stream().map(FactorArchiveManifest.Partition::year).toList();
            var manifestYears = manifest.partitions().stream()
                .map(FactorArchiveManifest.Partition::year).toList();
            if (!years.equals(manifestYears)) {
                throw new IllegalStateException("清单年份与本次结果不一致: " + manifestYears + " vs " + years);
            }
        }
    }

    /**
     * 读取探针：输出 manifest 首次/缓存加载耗时，以及指定日期走活动库还是归档。
     * 用于真实副本验收（含 getAllFactorsForDate 与 getFactors 耗时）。
     */
    public static void probe(Path dbFile, Path archiveDir, int keepYears, List<LocalDate> dates) {
        try (var db = open(dbFile);
             var archive = com.jujin.agent.local.storage.db.FactorArchive.at(archiveDir, keepYears)) {
            var store = new com.jujin.agent.local.storage.db.PrecomputedFactorStore(db,
                com.jujin.agent.local.storage.db.PrecomputedFactorStore.ReadMode.AUTO,
                com.jujin.agent.local.storage.db.PrecomputedFactorStore.WriteMode.JSON, archive);

            long t0 = System.nanoTime();
            var manifest = archive.manifest();
            long firstMs = (System.nanoTime() - t0) / 1_000_000;
            long t1 = System.nanoTime();
            archive.manifest();
            long cachedMs = (System.nanoTime() - t1) / 1_000_000;
            System.out.printf("manifest 首次加载: %d ms（%d 个分区），缓存命中: %d ms%n",
                firstMs, manifest.partitions().size(), cachedMs);

            for (LocalDate d : dates) {
                long active = activeRowsFor(db, d);
                long a0 = System.nanoTime();
                var all = store.getAllFactorsForDate(d);
                long allMs = (System.nanoTime() - a0) / 1_000_000;
                long g0 = System.nanoTime();
                var one = store.getFactors("600519", d);
                long oneMs = (System.nanoTime() - g0) / 1_000_000;
                String source = active > 0 ? "active" : (all.isEmpty() ? "none" : "archive");
                System.out.printf("probe %s: source=%s，getAllFactorsForDate=%d 只/%d ms，"
                        + "getFactors(600519)=%d 因子/%d ms%n",
                    d, source, all.size(), allMs, one.size(), oneMs);
            }
        }
    }

    private static long activeRowsFor(Database db, LocalDate date) {
        long n = 0;
        for (String table : List.of("precomputed_factors_v2", "tech_indicators_v2",
                "precomputed_factors", "tech_indicators")) {
            n += db.query("SELECT COUNT(*) FROM " + table + " WHERE as_of = :d")
                .bind("d", date).one(Long.class).orElse(0L);
        }
        return n;
    }

    private static void verifySamples(Database db, FactorArchiveManifest.Partition p) {
        var factorCatalog = new FactorKeyCatalog(db, FactorKeyCatalog.KIND_FACTOR);
        var techCatalog = new FactorKeyCatalog(db, FactorKeyCatalog.KIND_TECH);
        var factors = db.query("SELECT code, as_of, payload, format_version AS formatVersion "
                + "FROM precomputed_factors_v2 ORDER BY code, as_of LIMIT 20").list(Row.class);
        for (var r : factors) {
            var map = decode(r, factorCatalog, r.asString("code") + "@" + r.asString("as_of"));
            if (map.isEmpty()) continue;   // 空 payload 是合法结果
        }
        var tech = db.query("SELECT code, as_of, payload, format_version AS formatVersion "
                + "FROM tech_indicators_v2 ORDER BY code, as_of LIMIT 20").list(Row.class);
        for (var r : tech) {
            decode(r, techCatalog, r.asString("code") + "@" + r.asString("as_of") + " tech");
        }
        // 年份一致性：抽样行必须落在清单年份
        for (var r : factors) {
            LocalDate d = LocalDate.parse(r.asString("as_of").substring(0, 10));
            if (d.getYear() != p.year()) {
                throw new IllegalStateException("分区 " + p.file() + " 含非本年份行: " + d);
            }
        }
    }

    private static java.util.Map<String, Double> decode(Row row, FactorKeyCatalog catalog, String what) {
        Integer version = row.asInt("formatVersion");
        if (version == null || version != FactorCompactCodec.FORMAT_VERSION) {
            throw new IllegalStateException("分区 payload 版本不受支持（" + what + "）");
        }
        var byId = FactorCompactCodec.decode(row.asBytes("payload"));
        var out = new java.util.HashMap<String, Double>(byId.size() * 2);
        for (var e : byId.entrySet()) {
            String name = catalog.resolveName(e.getKey());
            if (name == null) {
                throw new IllegalStateException("分区 payload 含 catalog 未登记的 id="
                    + e.getKey() + "（" + what + "）");
            }
            out.put(name, e.getValue());
        }
        return out;
    }

    private static Database open(Path file) {
        return Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
    }

    /** 分区校验用普通 URL（不把归档切回 WAL）。 */
    private static Database openArchive(Path file) {
        return Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrlPlain(file), StoragePaths.SQLITE_USER, ""));
    }

    private static long count(Database db, String table) {
        return db.query("SELECT COUNT(*) FROM " + table).one(Long.class).orElse(0L);
    }

    private static String[] minMax(Database db) {
        var row = db.query("SELECT MIN(d) AS lo, MAX(d) AS hi FROM ("
                + "SELECT as_of AS d FROM precomputed_factors_v2 UNION ALL "
                + "SELECT as_of AS d FROM tech_indicators_v2)")
            .one(Row.class).orElse(null);
        if (row == null) return new String[]{null, null};
        return new String[]{row.asString("lo"), row.asString("hi")};
    }
}
