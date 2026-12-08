package com.jujin.agent.local.storage.maintenance;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.FactorArchive;
import com.jujin.agent.storage.contract.FactorArchiveManifest;
import com.jujin.agent.storage.contract.FactorCompactCodec;
import com.jujin.agent.local.storage.db.FactorKeyCatalog;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.agent.storage.port.FactorCaliber;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * factor 按年归档器：把活动库 {@code factor.db} 里早于保留窗口的年份搬到
 * {@code factor-archive/factor-YYYY.db}（只读分区），并原子更新 manifest。
 *
 * <h2>安全顺序（绝不半删）</h2>
 * <ol>
 *   <li>从活动库构建该年的**临时分区**，校验行数/日期范围/抽样解码；</li>
 *   <li>校验通过后原子替换正式分区文件（重跑同一年 = 新文件 + move，不原地改）；</li>
 *   <li>重建并原子写 manifest（先有清单，才能让读取侧看见分区）；</li>
 *   <li>最后才删除活动库该年行。任何一步失败都保留活动库数据。</li>
 * </ol>
 *
 * <p>只归档 **v2** 表；活动库若只有旧 JSON 行、没有 compact，直接报错让人先跑
 * {@code FactorCompactMigration}。
 */
public final class FactorArchiver {

    private static final Logger LOG = LoggerFactory.getLogger(FactorArchiver.class);

    /** 抽样校验的行数。 */
    private static final int VERIFY_SAMPLES = 20;

    private FactorArchiver() {}

    /** 归档结果（用于日志/工具输出）。 */
    public record Result(int keepYears, List<Integer> activeYears, List<Integer> archivedYears,
                         List<FactorArchiveManifest.Partition> partitions,
                         long activeFactorRowsBefore, long activeFactorRowsAfter) {}

    /**
     * 执行一次归档轮转（幂等）。
     *
     * @param activeDbFile 活动 factor.db（可写）
     * @param archiveDir   归档目录（不存在会创建）
     * @param keepYears    活动库保留的年数（含当前年），>=1
     * @param currentYear  当前年份（测试可注入）
     */
    public static Result run(Path activeDbFile, Path archiveDir, int keepYears, int currentYear)
            throws IOException {
        // 归档脚本路径：清理旧 JSON + VACUUM（活动库文件真正变小）。
        return run(activeDbFile, archiveDir, keepYears, currentYear, true, true);
    }

    /**
     * @param purgeLegacyJson 归档成功后是否同时删除活动库该年份的旧 JSON 行（factor + tech）。
     *                        true = 归档路径（默认，活动库才真正瘦身）；单元测试/只搬 v2 时可关。
     */
    public static Result run(Path activeDbFile, Path archiveDir, int keepYears, int currentYear,
                             boolean purgeLegacyJson) throws IOException {
        return run(activeDbFile, archiveDir, keepYears, currentYear, purgeLegacyJson, true);
    }

    /**
     * @param vacuum 删除活动行后是否 VACUUM 真正回收文件空间（默认 true）。
     *               不做 VACUUM 时行已删、页进入 freelist，但文件字节数不会下降。
     */
    public static Result run(Path activeDbFile, Path archiveDir, int keepYears, int currentYear,
                             boolean purgeLegacyJson, boolean vacuum) throws IOException {
        if (keepYears < 1) throw new IllegalArgumentException("keepYears 必须 >= 1");
        if (!Files.isRegularFile(activeDbFile)) {
            throw new IllegalArgumentException("活动 factor.db 不存在: " + activeDbFile);
        }
        Files.createDirectories(archiveDir);

        try (Database active = open(activeDbFile)) {
            PublicDatabases.migrate(active, StoragePaths.DB_FACTOR);
            long rowsBefore = countAll(active);

            Set<Integer> yearsInActive = yearsWithData(active);
            if (yearsInActive.isEmpty() && count(active, "precomputed_factors") > 0) {
                throw new IllegalStateException("活动库只有旧 JSON 行、没有 v2 行：请先运行 "
                    + "FactorCompactTool（或 scripts/compact-factor-db.sh）再归档");
            }

            List<Integer> activeYears = activeYears(currentYear, keepYears);
            assertNoJsonOnlyArchivedYears(active, activeYears);
            var archivedYears = new ArrayList<Integer>();
            var yearsToArchive = new TreeSet<>(yearsInActive);
            yearsToArchive.removeAll(activeYears);

            for (int year : yearsToArchive) {
                String name = FactorArchive.PARTITION_PREFIX + year + FactorArchive.PARTITION_SUFFIX;
                Path target = archiveDir.resolve(name);
                if (rowsForYear(active, year) == 0) {
                    // 该年已归档过（活动行已删）：保留现有文件，后面统一重建清单
                    if (!Files.isRegularFile(target)) {
                        LOG.warn("[factor-archive] {} 年在活动库无数据且无分区文件，跳过", year);
                    }
                    continue;
                }
                buildPartition(active, activeDbFile, archiveDir, target, year);
                archivedYears.add(year);
                LOG.info("[factor-archive] 已归档 {} → {}", year, target);
            }

            // 重建清单（把目录里所有分区都登记；未登记/缺失会在这里暴露）
            var partitions = rebuildManifest(archiveDir, keepYears, activeYears, currentYear);

            // 清单写成功之后才删活动行
            long deletedRows = 0;
            for (var p : partitions) {
                if (activeYears.contains(p.year())) continue;
                long removed = deleteYear(active, p.year(), purgeLegacyJson);
                deletedRows += removed;
                if (removed > 0) {
                    LOG.info("[factor-archive] 活动库删除 {} 年 {} 行（已归档并校验）", p.year(), removed);
                }
            }
            if (vacuum && deletedRows > 0) {
                // 只删行时文件不会变小（页进 freelist）；VACUUM 后活动库才真正瘦身。
                long sizeBefore = Files.size(activeDbFile);
                long t0 = System.currentTimeMillis();
                active.execute("VACUUM");
                LOG.info("[factor-archive] VACUUM 完成：{} → {} 字节（{}ms）",
                    sizeBefore, Files.size(activeDbFile), System.currentTimeMillis() - t0);
            }

            long rowsAfter = countAll(active);
            LOG.info("[factor-archive] 完成：activeYears={} 归档年份={} 分区数={} 活动行 {} → {}",
                activeYears, archivedYears,
                partitions.stream().map(FactorArchiveManifest.Partition::year).toList(),
                rowsBefore, rowsAfter);
            return new Result(keepYears, activeYears, archivedYears, partitions, rowsBefore, rowsAfter);
        }
    }

    // ═══════════════════════════════════════════════════════════
    // 分区构建
    // ═══════════════════════════════════════════════════════════

    private static void buildPartition(Database active, Path activeDbFile, Path archiveDir,
                                       Path target, int year) throws IOException {
        Path tmp = archiveDir.resolve("." + target.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        long expectedRows = countForYear(active, "precomputed_factors_v2", year);
        long expectedTech = countForYear(active, "tech_indicators_v2", year);
        String[] expectedMinMax = minMaxForYear(active, year);

        try (Database part = openArchive(tmp)) {
            PublicDatabases.migrate(part, StoragePaths.DB_FACTOR);
            part.execute("ATTACH DATABASE '" + sqlPath(activeDbFile) + "' AS src");
            try {
                part.transaction(() -> {
                    part.query("INSERT INTO main.factor_key_catalog "
                            + "SELECT * FROM src.factor_key_catalog").execute();
                    part.query("INSERT INTO main.precomputed_factors_v2 "
                            + "SELECT * FROM src.precomputed_factors_v2 WHERE as_of >= :lo AND as_of < :hi")
                        .bind("lo", yearLo(year)).bind("hi", yearHi(year)).execute();
                    part.query("INSERT INTO main.tech_indicators_v2 "
                            + "SELECT * FROM src.tech_indicators_v2 WHERE as_of >= :lo AND as_of < :hi")
                        .bind("lo", yearLo(year)).bind("hi", yearHi(year)).execute();
                });
            } finally {
                part.execute("DETACH DATABASE src");
            }

            long rows = count(part, "precomputed_factors_v2");
            long tech = count(part, "tech_indicators_v2");
            if (rows != expectedRows || tech != expectedTech) {
                throw new IllegalStateException("归档分区行数不一致（" + year + "）：期望 "
                    + expectedRows + "/" + expectedTech + "，实际 " + rows + "/" + tech);
            }
            var minMax = minMaxAll(part);
            if (!java.util.Objects.equals(minMax[0], expectedMinMax[0])
                || !java.util.Objects.equals(minMax[1], expectedMinMax[1])) {
                throw new IllegalStateException("归档分区日期范围不一致（" + year + "）：期望 "
                    + expectedMinMax[0] + ".." + expectedMinMax[1] + "，实际 "
                    + minMax[0] + ".." + minMax[1]);
            }
            verifySamples(active, part, year);
            // 归档是只读产物：收尾成 DELETE 日志模式，避免读侧生成 -wal/-shm
            makeSelfContained(part);
        }

        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 抽样：活动库与分区解码后必须完全一致。 */
    private static void verifySamples(Database active, Database part, int year) {
        var codes = active.query("SELECT DISTINCT code FROM precomputed_factors_v2 "
                + "WHERE as_of >= :lo AND as_of < :hi ORDER BY code LIMIT " + VERIFY_SAMPLES)
            .bind("lo", yearLo(year)).bind("hi", yearHi(year)).list(String.class);
        var activeCatalog = new FactorKeyCatalog(active, FactorKeyCatalog.KIND_FACTOR);
        var partCatalog = new FactorKeyCatalog(part, FactorKeyCatalog.KIND_FACTOR);
        for (String code : codes) {
            var a = active.query("SELECT as_of, payload, format_version AS formatVersion "
                    + "FROM precomputed_factors_v2 WHERE code = :c AND as_of >= :lo AND as_of < :hi "
                    + "ORDER BY as_of DESC LIMIT 1")
                .bind("c", code).bind("lo", yearLo(year)).bind("hi", yearHi(year))
                .one(Row.class).orElse(null);
            if (a == null) continue;
            var b = part.query("SELECT payload, format_version AS formatVersion "
                    + "FROM precomputed_factors_v2 WHERE code = :c AND as_of = :d")
                .bind("c", code).bind("d", a.asString("as_of")).one(Row.class).orElse(null);
            if (b == null) {
                throw new IllegalStateException("归档分区缺样本行: " + code + "@" + a.asString("as_of"));
            }
            var ma = decode(a, activeCatalog, code);
            var mb = decode(b, partCatalog, code);
            if (!FactorCompactCodec.sameAtStoragePrecision(ma, mb)) {
                throw new IllegalStateException("归档分区样本不一致: " + code + "@" + a.asString("as_of"));
            }
        }
    }

    // ═══════════════════════════════════════════════════════════
    // manifest / 活动行删除
    // ═══════════════════════════════════════════════════════════

    private static List<FactorArchiveManifest.Partition> rebuildManifest(
            Path archiveDir, int keepYears, List<Integer> activeYears, int currentYear) throws IOException {
        var partitions = new ArrayList<FactorArchiveManifest.Partition>();
        try (var files = Files.list(archiveDir)) {
            for (Path f : files.filter(Files::isRegularFile).sorted().toList()) {
                String name = f.getFileName().toString();
                var m = java.util.regex.Pattern.compile("factor-(\\d{4})\\.db").matcher(name);
                if (!m.matches()) continue;
                int year = Integer.parseInt(m.group(1));
                try (Database part = openArchive(f)) {
                    long rows = count(part, "precomputed_factors_v2");
                    long tech = count(part, "tech_indicators_v2");
                    var minMax = minMaxAll(part);
                    Integer fmt = part.query(
                            "SELECT MAX(format_version) AS v FROM precomputed_factors_v2")
                        .one(Row.class).map(r -> r.asInt("v")).orElse(FactorCompactCodec.FORMAT_VERSION);
                    if (rows > 0 && (minMax[0] == null || LocalDate.parse(minMax[0]).getYear() != year)) {
                        throw new IllegalStateException("归档分区 " + name + " 的内容不在 " + year
                            + " 年（" + minMax[0] + ".." + minMax[1] + "）");
                    }
                    long mtime = Files.getLastModifiedTime(f).toMillis();
                    // 旧分区（可能是 WAL 模式）也转成自包含文件，避免读时产生 -wal/-shm
                    makeSelfContained(part);
                    partitions.add(new FactorArchiveManifest.Partition(year, name, rows, tech,
                        minMax[0], minMax[1], fmt == null ? FactorCompactCodec.FORMAT_VERSION : fmt,
                        Instant.ofEpochMilli(mtime).toString(), Files.size(f), mtime));
                }
            }
        }
        var manifest = new FactorArchiveManifest(FactorArchiveManifest.VERSION,
            FactorCaliber.CURRENT, keepYears, activeYears, partitions, Instant.now().toString());
        manifest.writeAtomic(archiveDir.resolve(FactorArchive.MANIFEST_FILE));
        return partitions;
    }

    /**
     * 删除活动库某年行（v2 必删；{@code purgeLegacyJson} 时连旧 JSON 行一起删）。
     * 调用点已保证：分区文件、行数/日期/抽样校验、manifest 原子写全部成功。
     */
    private static long deleteYear(Database active, int year, boolean purgeLegacyJson) {
        final long[] removed = {0};
        active.transaction(() -> {
            removed[0] += active.query(
                    "DELETE FROM precomputed_factors_v2 WHERE as_of >= :lo AND as_of < :hi")
                .bind("lo", yearLo(year)).bind("hi", yearHi(year)).execute().rows();
            removed[0] += active.query(
                    "DELETE FROM tech_indicators_v2 WHERE as_of >= :lo AND as_of < :hi")
                .bind("lo", yearLo(year)).bind("hi", yearHi(year)).execute().rows();
            if (purgeLegacyJson) {
                removed[0] += active.query(
                        "DELETE FROM precomputed_factors WHERE as_of >= :lo AND as_of < :hi")
                    .bind("lo", yearLo(year)).bind("hi", yearHi(year)).execute().rows();
                removed[0] += active.query(
                        "DELETE FROM tech_indicators WHERE as_of >= :lo AND as_of < :hi")
                    .bind("lo", yearLo(year)).bind("hi", yearHi(year)).execute().rows();
            }
        });
        return removed[0];
    }

    // ═══════════════════════════════════════════════════════════
    // 查询助手
    // ═══════════════════════════════════════════════════════════

    /** 活动保留年份（升序）：[currentYear-keep+1 .. currentYear]。 */
    public static List<Integer> activeYears(int currentYear, int keepYears) {
        var years = new ArrayList<Integer>(keepYears);
        for (int y = currentYear - keepYears + 1; y <= currentYear; y++) years.add(y);
        return years;
    }

    private static Set<Integer> yearsWithData(Database db) {
        var years = new LinkedHashSet<Integer>();
        for (String table : List.of("precomputed_factors_v2", "tech_indicators_v2")) {
            var list = db.query("SELECT DISTINCT substr(as_of, 1, 4) AS y FROM " + table
                    + " ORDER BY y").list(String.class);
            for (String y : list) {
                if (y != null && !y.isBlank()) years.add(Integer.parseInt(y));
            }
        }
        return years;
    }

    /**
     * 归档前检查：早于保留窗口的年份若"只有旧 JSON、没有 v2"，归档会搬不动它却也不报错，
     * 活动库会永久留着大 JSON。这里显式失败，要求先 compact。
     */
    private static void assertNoJsonOnlyArchivedYears(Database db, List<Integer> activeYears) {
        int oldestActive = activeYears.get(0);
        var jsonYears = new TreeSet<Integer>();
        for (String table : List.of("precomputed_factors", "tech_indicators")) {
            for (String y : db.query("SELECT DISTINCT substr(as_of,1,4) AS y FROM " + table
                    + " WHERE as_of < :cutoff ORDER BY y")
                .bind("cutoff", yearLo(oldestActive)).list(String.class)) {
                if (y != null && !y.isBlank()) jsonYears.add(Integer.parseInt(y));
            }
        }
        for (int year : jsonYears) {
            long json = countForYear(db, "precomputed_factors", year)
                + countForYear(db, "tech_indicators", year);
            long v2 = countForYear(db, "precomputed_factors_v2", year)
                + countForYear(db, "tech_indicators_v2", year);
            if (json > 0 && v2 == 0) {
                throw new IllegalStateException("活动库 " + year + " 年只有旧 JSON 行（" + json
                    + " 行）、没有 v2：归档搬不动它，请先运行 FactorCompactTool（或 "
                    + "scripts/compact-factor-db.sh）再归档");
            }
        }
    }

    private static long rowsForYear(Database db, int year) {
        return countForYear(db, "precomputed_factors_v2", year)
            + countForYear(db, "tech_indicators_v2", year);
    }

    /** 年份边界 [lo, hi)：用 as_of 上的索引，避免 substr() 全表扫（大库上 yearly 删除会慢数十倍）。 */
    private static String yearLo(int year) { return year + "-01-01"; }
    private static String yearHi(int year) { return (year + 1) + "-01-01"; }

    private static long countForYear(Database db, String table, int year) {
        return db.query("SELECT COUNT(*) FROM " + table + " WHERE as_of >= :lo AND as_of < :hi")
            .bind("lo", yearLo(year)).bind("hi", yearHi(year))
            .one(Long.class).orElse(0L);
    }

    /** 某年跨因子+技术指标两表的 [min,max]（只有 tech 行的年份也要有日期范围）。 */
    private static String[] minMaxForYear(Database db, int year) {
        var row = db.query("SELECT MIN(d) AS lo, MAX(d) AS hi FROM ("
                + "SELECT as_of AS d FROM precomputed_factors_v2 WHERE as_of >= :lo AND as_of < :hi UNION ALL "
                + "SELECT as_of AS d FROM tech_indicators_v2 WHERE as_of >= :lo AND as_of < :hi)")
            .bind("lo", yearLo(year)).bind("hi", yearHi(year))
            .one(Row.class).orElse(null);
        if (row == null) return new String[]{null, null};
        return new String[]{row.asString("lo"), row.asString("hi")};
    }

    private static long countAll(Database db) {
        return count(db, "precomputed_factors_v2") + count(db, "tech_indicators_v2");
    }

    private static long count(Database db, String table) {
        return db.query("SELECT COUNT(*) FROM " + table).one(Long.class).orElse(0L);
    }

    /** 跨因子+技术指标两表的 [min,max]。 */
    private static String[] minMaxAll(Database db) {
        var row = db.query("SELECT MIN(d) AS lo, MAX(d) AS hi FROM ("
                + "SELECT as_of AS d FROM precomputed_factors_v2 UNION ALL "
                + "SELECT as_of AS d FROM tech_indicators_v2)")
            .one(Row.class).orElse(null);
        if (row == null) return new String[]{null, null};
        return new String[]{row.asString("lo"), row.asString("hi")};
    }

    private static java.util.Map<String, Double> decode(Row row, FactorKeyCatalog catalog, String what) {
        var byId = FactorCompactCodec.decode(row.asBytes("payload"));
        var out = new java.util.HashMap<String, Double>(byId.size() * 2);
        for (var e : byId.entrySet()) {
            String name = catalog.resolveName(e.getKey());
            if (name == null) {
                throw new IllegalStateException("payload 含 catalog 未登记的 id=" + e.getKey() + "（" + what + "）");
            }
            out.put(name, e.getValue());
        }
        return out;
    }

    /** 归档分区收尾：checkpoint 后切到 DELETE 日志模式（文件自包含，只读打开不生成 -shm）。 */
    private static void makeSelfContained(Database db) {
        try {
            db.query("PRAGMA wal_checkpoint(TRUNCATE)").list(Row.class);
            db.query("PRAGMA journal_mode=DELETE").one(String.class);
        } catch (RuntimeException e) {
            LOG.debug("[factor-archive] 切换归档分区日志模式失败（继续）: {}", e.getMessage());
        }
    }

    private static Database open(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        return Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
    }

    /** 归档分区用普通 URL（无 WAL 参数）打开，避免把已自包含的分区又切回 WAL。 */
    private static Database openArchive(Path file) {
        return Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrlPlain(file), StoragePaths.SQLITE_USER, ""));
    }

    private static String sqlPath(Path file) {
        return file.toAbsolutePath().toString().replace("'", "''");
    }
}
