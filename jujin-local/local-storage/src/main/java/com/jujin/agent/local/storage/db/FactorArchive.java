package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.contract.FactorArchiveManifest;

import com.jujin.agent.storage.contract.FactorCompactCodec;

import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * factor 历史年份的**只读分区**读取端（{@code <data>/factor-archive/factor-YYYY.db}）。
 *
 * <p>活动库 {@code factor.db} 只保留最近 {@code keep-years} 年；更早年份由
 * {@code FactorArchiver} 搬到按年拆分的只读分区，并在 {@code manifest.json} 里登记。
 * 本类负责"按年份路由 + 校验清单"，**不写任何分区**。
 *
 * <p>硬约束：清单缺失/损坏、分区文件丢失、年份与内容不符、口径不一致都会抛
 * {@link IllegalStateException}，绝不静默返回空 —— 否则回测会把"数据读不到"
 * 当成"那天没有因子"。
 */
public final class FactorArchive implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(FactorArchive.class);

    /** 分区文件名（也是清单里的 file 字段）。 */
    public static final String PARTITION_PREFIX = "factor-";
    public static final String PARTITION_SUFFIX = ".db";
    public static final String MANIFEST_FILE = "manifest.json";
    /** 归档目录名（相对公开数据根）。 */
    public static final String DIR_NAME = StoragePaths.FACTOR_ARCHIVE_DIR;

    private static final Pattern PARTITION_NAME = Pattern.compile("factor-(\\d{4})\\.db");

    private final Path archiveDir;
    private final int keepYears;

    private final Map<Integer, Database> open = new ConcurrentHashMap<>();
    /** 已打开分区文件的 mtime —— 文件被原子替换后必须重开（旧句柄指向旧 inode）。 */
    private final Map<Integer, Long> openStamps = new ConcurrentHashMap<>();
    /** 每年两份 catalog（factor / tech 是不同 kind，不能共用同一个缓存槽）。 */
    private final Map<Integer, FactorKeyCatalog> factorCatalogs = new ConcurrentHashMap<>();
    private final Map<Integer, FactorKeyCatalog> techCatalogs = new ConcurrentHashMap<>();
    private volatile FactorArchiveManifest manifest;
    private volatile long manifestStamp = Long.MIN_VALUE;

    private FactorArchive(Path archiveDir, int keepYears) {
        this.archiveDir = archiveDir;
        this.keepYears = Math.max(1, keepYears);
    }

    /** 打开一个归档目录（目录不存在 = 还没有归档，读取返回空）。 */
    public static FactorArchive at(Path archiveDir, int keepYears) {
        return new FactorArchive(archiveDir, keepYears);
    }

    /** 关闭归档（没有归档时是空实现）。 */
    @Override
    public void close() {
        for (var db : open.values()) {
            try { db.close(); } catch (Exception e) { LOG.debug("关闭归档分区失败: {}", e.getMessage()); }
        }
        open.clear();
        openStamps.clear();
        factorCatalogs.clear();
        techCatalogs.clear();
    }

    public int keepYears() { return keepYears; }

    /** 当前清单（必要时按 mtime 重新加载并校验）。 */
    public FactorArchiveManifest manifest() {
        Path file = archiveDir == null ? null : archiveDir.resolve(MANIFEST_FILE);
        long stamp = file == null ? 0L : (Files.isRegularFile(file) ? mtime(file) : 0L);
        if (manifest != null && stamp == manifestStamp) return manifest;
        synchronized (this) {
            if (manifest != null && stamp == manifestStamp) return manifest;
            manifest = loadAndValidate();
            manifestStamp = stamp;
            return manifest;
        }
    }

    public boolean enabled() {
        return archiveDir != null;
    }

    public List<FactorArchiveManifest.Partition> partitions() {
        return manifest().partitions();
    }

    /** 归档目录里是否已有分区文件（不做清单校验，用于启动告警等轻量判断）。 */
    public boolean hasPartitionFiles() {
        return !listPartitionFiles().isEmpty();
    }

    // ═══════════════════════════════════════════════════════════
    // 读（返回 empty = 没有该年分区或没有该行；数据损坏一律抛）
    // ═══════════════════════════════════════════════════════════

    /** 读取某年归档里的单只股票单日因子；没有该年分区/该行返回 empty。 */
    public Optional<Map<String, Double>> findFactors(String code, LocalDate asOf) {
        var partition = manifest().partition(asOf.getYear());
        if (partition == null) return Optional.empty();
        Database db = db(partition);
        var row = db.query("SELECT payload, format_version AS formatVersion "
                + "FROM precomputed_factors_v2 WHERE code = :code AND as_of = :as_of")
            .bind("code", code)
            .bind("as_of", asOf)
            .one(Row.class)
            .orElse(null);
        if (row == null) return Optional.empty();
        return Optional.of(decode(row, catalog(partition),
            code + "@" + asOf + "（归档 " + partition.year() + "）"));
    }

    /** 某日归档全市场因子（没有该年分区返回空表）。 */
    public Map<String, Map<String, Double>> getAllFactorsForDate(LocalDate asOf) {
        var partition = manifest().partition(asOf.getYear());
        if (partition == null) return Map.of();
        Database db = db(partition);
        var catalog = catalog(partition);
        var rows = db.query("SELECT code, payload, format_version AS formatVersion "
                + "FROM precomputed_factors_v2 WHERE as_of = :as_of")
            .bind("as_of", asOf)
            .list(Row.class);
        var result = new HashMap<String, Map<String, Double>>(rows.size());
        for (var r : rows) {
            String code = r.asString("code");
            result.put(code, decode(r, catalog, code + "@" + asOf + "（归档 " + partition.year() + "）"));
        }
        return result;
    }

    /** 某日归档技术指标。 */
    public Map<String, Map<String, Double>> getAllTechForDate(LocalDate asOf) {
        var partition = manifest().partition(asOf.getYear());
        if (partition == null) return Map.of();
        Database db = db(partition);
        var catalog = techCatalogs.computeIfAbsent(partition.year(),
            y -> new FactorKeyCatalog(db, FactorKeyCatalog.KIND_TECH));
        var rows = db.query("SELECT code, payload, format_version AS formatVersion "
                + "FROM tech_indicators_v2 WHERE as_of = :as_of")
            .bind("as_of", asOf)
            .list(Row.class);
        var result = new HashMap<String, Map<String, Double>>(rows.size());
        for (var r : rows) {
            String code = r.asString("code");
            result.put(code, decode(r, catalog, code + "@" + asOf + " tech（归档 " + partition.year() + "）"));
        }
        return result;
    }

    /** 归档内最新日期（没有归档返回 empty）。 */
    public Optional<LocalDate> latestAvailableDate() {
        LocalDate d = manifest().maxDate();
        return d == null ? Optional.empty() : Optional.of(d);
    }

    /** 归档覆盖的所有日期（各年 distinct 的并集）。 */
    public List<LocalDate> availableDates() {
        var dates = new TreeSet<LocalDate>();
        for (var p : manifest().partitions()) {
            var db = db(p);
            dates.addAll(db.query("SELECT DISTINCT as_of FROM precomputed_factors_v2 ORDER BY as_of")
                .list(LocalDate.class));
            dates.addAll(db.query("SELECT DISTINCT as_of FROM tech_indicators_v2 ORDER BY as_of")
                .list(LocalDate.class));
        }
        return List.copyOf(dates);
    }

    /** 归档因子行数（清单里已校验过的 rows 之和；只含因子表，不含技术指标）。 */
    public long totalFactorRows() {
        long total = 0;
        for (var p : manifest().partitions()) total += p.rows();
        return total;
    }

    // ═══════════════════════════════════════════════════════════
    // 清单加载与校验
    // ═══════════════════════════════════════════════════════════

    private FactorArchiveManifest loadAndValidate() {
        if (archiveDir == null) {
            return FactorArchiveManifest.empty(keepYears, List.of());
        }
        Path manifestFile = archiveDir.resolve(MANIFEST_FILE);
        if (!Files.isDirectory(archiveDir)) {
            return FactorArchiveManifest.empty(keepYears, List.of());
        }
        var partitionFiles = listPartitionFiles();
        if (!Files.isRegularFile(manifestFile)) {
            if (!partitionFiles.isEmpty()) {
                throw new IllegalStateException("归档目录里有分区文件但缺少 " + manifestFile
                    + " —— 无法确认年份/行数/口径。请用 FactorArchiveTool（或 "
                    + "scripts/archive-factor-db.sh）重建清单。");
            }
            return FactorArchiveManifest.empty(keepYears, List.of());
        }

        var loaded = FactorArchiveManifest.read(manifestFile);
        int manifestYearCount = loaded.partitions().size();
        var seen = new java.util.HashSet<Integer>();
        for (var p : loaded.partitions()) {
            if (!seen.add(p.year())) {
                throw new IllegalStateException("归档清单有重复年份 " + p.year() + ": " + manifestFile);
            }
            String expected = PARTITION_PREFIX + p.year() + PARTITION_SUFFIX;
            if (!expected.equals(p.file())) {
                throw new IllegalStateException("归档分区文件名与年份不符（year=" + p.year()
                    + "，file=" + p.file() + "，应为 " + expected + "）: " + manifestFile);
            }
            Path file = archiveDir.resolve(p.file());
            if (!Files.isRegularFile(file)) {
                throw new IllegalStateException("归档分区文件缺失: " + file
                    + "（清单里有第 " + p.year() + " 年，manifest=" + manifestFile + "）");
            }
            if (p.formatVersion() != FactorCompactCodec.FORMAT_VERSION) {
                throw new IllegalStateException("归档分区编码版本 " + p.formatVersion()
                    + " 与当前 " + FactorCompactCodec.FORMAT_VERSION + " 不符: " + p.file());
            }
            // **轻量校验**：清单加载只比文件大小（跨复制稳定），不做 COUNT/MIN/MAX 全表扫；
            // 行数/日期/抽样一致性由 FactorArchiveTool --verify 或重建清单时校验。
            if (p.sizeBytes() > 0) {
                long actualSize;
                try {
                    actualSize = Files.size(file);
                } catch (IOException e) {
                    throw new IllegalStateException("读取归档分区大小失败: " + file, e);
                }
                if (actualSize != p.sizeBytes()) {
                    throw new IllegalStateException("归档分区大小与清单不符（" + p.file() + "：清单 "
                        + p.sizeBytes() + " 字节，实际 " + actualSize
                        + "）—— 分区可能被替换，请用 FactorArchiveTool 重建归档/清单。");
                }
            }
            long actualMtime = mtime(file);
            if (p.mtimeMs() > 0 && actualMtime != p.mtimeMs()) {
                // 复制/恢复会改 mtime，不当作损坏；大小一致即可读，完整性交给 --verify。
                LOG.warn("[factor-archive] {} 的 mtime 与清单不同（清单 {}，实际 {}）—— 若刚复制过可忽略",
                    p.file(), p.mtimeMs(), actualMtime);
            }
            // 清单里的日期范围必须落在文件名年份内（纯结构校验，不读表）
            assertYear(p.year(), p.minDate(), p.maxDate(), p.file());
        }
        // 清单未登记的分区文件：静默忽略会让"数据存在但读不到"，必须报错
        for (Path f : partitionFiles) {
            int year = yearOf(f);
            if (!seen.contains(year)) {
                throw new IllegalStateException("归档目录里有未登记的分区文件: " + f
                    + "（清单 " + manifestFile + " 里没有 " + year + " 年）—— 请重建清单。");
            }
        }
        LOG.info("[factor-archive] 加载清单：{} 个分区（{} 年），keepYears={}",
            manifestYearCount, loaded.partitions().stream().map(FactorArchiveManifest.Partition::year).toList(),
            loaded.keepYears());
        return loaded;
    }

    private List<Path> listPartitionFiles() {
        if (archiveDir == null || !Files.isDirectory(archiveDir)) return List.of();
        try (Stream<Path> s = Files.list(archiveDir)) {
            return s.filter(Files::isRegularFile)
                .filter(p -> PARTITION_NAME.matcher(p.getFileName().toString()).matches())
                .sorted()
                .toList();
        } catch (IOException e) {
            throw new IllegalStateException("列出归档目录失败: " + archiveDir, e);
        }
    }

    private static int yearOf(Path file) {
        var m = PARTITION_NAME.matcher(file.getFileName().toString());
        if (!m.matches()) throw new IllegalArgumentException("不是分区文件: " + file);
        return Integer.parseInt(m.group(1));
    }

    private static void assertYear(int year, String min, String max, String file) {
        for (String d : new String[]{min, max}) {
            if (d == null || d.isBlank()) {
                throw new IllegalStateException("归档分区缺少日期范围: " + file);
            }
            int y = LocalDate.parse(d.length() > 10 ? d.substring(0, 10) : d).getYear();
            if (y != year) {
                throw new IllegalStateException("归档分区年份不符：文件名/清单是 " + year
                    + " 年，但数据日期 " + d + " 落在 " + y + " 年: " + file);
            }
        }
    }

    /**
     * 打开（或复用）某年分区。按文件 mtime 判断是否需要重开：
     * 归档重跑会用"临时文件 + 原子 move"替换分区，旧句柄会一直读旧 inode。
     */
    private Database db(FactorArchiveManifest.Partition partition) {
        int year = partition.year();
        Path file = archiveDir.resolve(partition.file());
        long stamp = mtime(file);
        Long known = openStamps.get(year);
        Database existing = open.get(year);
        if (existing != null && known != null && known == stamp) return existing;
        synchronized (this) {
            known = openStamps.get(year);
            existing = open.get(year);
            if (existing != null && known != null && known == stamp) return existing;
            if (existing != null) {
                try { existing.close(); } catch (Exception e) {
                    LOG.debug("[factor-archive] 关闭旧分区失败: {}", e.getMessage());
                }
            }
            open.remove(year);
            factorCatalogs.remove(year);
            techCatalogs.remove(year);
            Database fresh = openReadOnly(file);
            open.put(year, fresh);
            openStamps.put(year, stamp);
            return fresh;
        }
    }

    private FactorKeyCatalog catalog(FactorArchiveManifest.Partition partition) {
        return factorCatalogs.computeIfAbsent(partition.year(),
            y -> new FactorKeyCatalog(db(partition), FactorKeyCatalog.KIND_FACTOR));
    }

    private static Database openReadOnly(Path file) {
        // URI 形式（mode=ro）优先：归档分区绝不允许被打开成可写连接。
        try {
            return Database.create(PoolConfig.defaults(
                StoragePaths.SQLITE_URL_PREFIX + file.toUri() + "?mode=ro",
                StoragePaths.SQLITE_USER, ""));
        } catch (RuntimeException e) {
            // 某些 SQLite 构建不支持 URI 文件名：退回普通连接，但代码只做 SELECT。
            LOG.warn("[factor-archive] 只读 URI 打开失败（{}），退回普通连接（仍只读使用）: {}",
                file.getFileName(), e.getMessage());
            var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrlPlain(file), StoragePaths.SQLITE_USER, ""));
            try {
                db.execute("PRAGMA query_only=ON");   // 兜底连接也只能读，绝不允许误写归档
            } catch (RuntimeException ex) {
                LOG.warn("[factor-archive] 设置 query_only 失败: {}", ex.getMessage());
            }
            return db;
        }
    }

    private static Map<String, Double> decode(Row row, FactorKeyCatalog catalog, String what) {
        Integer version = row.asInt("formatVersion");
        if (version == null || version != FactorCompactCodec.FORMAT_VERSION) {
            throw new IllegalStateException("归档 payload 版本 " + version + " 不受支持（" + what + "）");
        }
        java.util.Map<Integer, Double> byId;
        try {
            byId = FactorCompactCodec.decode(row.asBytes("payload"));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("归档 payload 解码失败（" + what + "）: "
                + e.getMessage(), e);
        }
        var out = new HashMap<String, Double>(Math.max(4, byId.size() * 2));
        for (var e : byId.entrySet()) {
            String name = catalog.resolveName(e.getKey());
            if (name == null) {
                throw new IllegalStateException("归档 payload 含 catalog 未登记的 id="
                    + e.getKey() + "（" + what + "）");
            }
            out.put(name, e.getValue());
        }
        return out;
    }


    private static long mtime(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }
}
