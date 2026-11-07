package com.jujin.agent.data.db;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.data.TradingCalendar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Fixed-record binary K-line storage — one file per stock.
 *
 * <h3>Format V2 (current, 56 bytes/record)</h3>
 * <pre>
 * Offset  Size   Type    Field
 * 0       4      int32   trade_date (epoch days since 1970-01-01)
 * 4       8      float64 open
 * 12      8      float64 high
 * 20      8      float64 low
 * 28      8      float64 close
 * 36      8      int64   volume
 * 44      8      float64 amount (成交额, 元)
 * 52      4      float32 _reserved
 * </pre>
 *
 * <h3>Format V1 (legacy, 44 bytes/record — migrated on first read)</h3>
 * Same layout without amount and reserved fields.
 *
 * <h3>Period suffix convention</h3>
 * <ul>
 *   <li>Daily:   {@code 600519.bin}</li>
 *   <li>Weekly:  {@code 600519_W.bin}</li>
 *   <li>Monthly: {@code 600519_M.bin}</li>
 * </ul>
 *
 * <p>No external dependencies — pure Java NIO.
 * Replaces the H2-based KLineRepository.
 */
public final class KlineStore {

    private static final Logger LOG = LoggerFactory.getLogger(KlineStore.class);

    /** Legacy format size (44 bytes) — OHLCV only, no amount. */
    private static final int RECORD_SIZE_V1 = 44;
    /** Current format size (56 bytes) — OHLCV + amount + reserved. */
    public static final int RECORD_SIZE = 56;

    /** K-line period, used as filename suffix. */
    public enum Period {
        DAILY("", "D"),
        WEEKLY("_W", "W"),
        MONTHLY("_M", "M");

        /** 旧 .bin 文件名后缀（只剩导入工具用）。 */
        final String suffix;
        /** SQLite `bars.period` 取值 —— 存储里的语义编码，不再是文件名后缀。 */
        final String code;

        Period(String suffix, String code) { this.suffix = suffix; this.code = code; }

        public String code() { return code; }
    }

    /** 指数 K 线子目录 — 指数与股票严格分离，指数只作收益基准，不进交易宇宙。 */
    public static final String INDEX_SUBDIR = "index";

    private final Path baseDir;
    /** 复权因子存储（方案 A）：K 线存真实价，读取时按累计因子转前复权。 */
    private final AdjFactorStore adjFactorStore;

    /** 同一 JVM 内按文件粒度的写锁 — 跨进程由 FileChannel.lock() 承担。 */
    private final java.util.concurrent.ConcurrentHashMap<Path, Object> fileLocks =
        new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 复权因子存储按引用注入 — 与写侧（TencentFq 适配器/回填）共享同一实例。
     * 此前自建第二实例会使先读结果永久缓存，保存因子后仍按未复权读出（P0）。
     */
    /** SQLite 存储（quote.db.bars）—— 2026-11-06 起是唯一实现；.bin 只剩导入/诊断用途。 */
    private final QuoteBars bars;

    /**
     * 自足构造（测试/工具）：在 dataDir 下自建 {@code quote.db} 并迁移建表。
     *
     * <p>生产走容器注入（{@code PublicDatabases} 统一持有连接池）；
     * 这条只为"不想搭一整套容器"的调用方留，语义与生产一致（同一个库、同一套 schema）。
     */
    public KlineStore(Path baseDir, AdjFactorStore adjFactorStore) {
        this.baseDir = baseDir.resolve(StoragePaths.MARKET_KLINE);
        this.adjFactorStore = adjFactorStore;
        Path file = baseDir.resolve(StoragePaths.DB_QUOTE);
        try {
            java.nio.file.Files.createDirectories(file.getParent());
        } catch (java.io.IOException ignored) { }
        var db = com.jujin.freeway.db.Database.create(com.jujin.freeway.db.PoolConfig.defaults(
            StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
        this.bars = new QuoteBars(db);
    }

    @Inject
    public KlineStore(@Inject("dataDir") Path baseDir, AdjFactorStore adjFactorStore,
                      QuoteBars bars) {
        this.baseDir = baseDir.resolve(StoragePaths.MARKET_KLINE);
        this.adjFactorStore = adjFactorStore;
        this.bars = bars;
    }

    /** 取存储实现（测试/工具用；生产由容器注入）。 */
    QuoteBars barsOrThrow() {
        if (bars == null) {
            throw new IllegalStateException(
                "KlineStore 未绑定 QuoteBars —— 生产路径必须走 SQLite（quote.db.bars）");
        }
        return bars;
    }

    /** Simple K-line bar record used for I/O. Includes amount. */
    public record Bar(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                      BigDecimal close, long volume, BigDecimal amount) implements KLineBar {
        public Bar {
            if (amount == null) amount = BigDecimal.ZERO;
        }
    }

    // ── Read ────────────────────────────────────────────

    /** Query daily bars in date range (default CN market). */
    public List<KLineBar> query(String code, LocalDate from, LocalDate to) {
        return query(code, Market.CN, Period.DAILY, from, to);
    }

    /** Query daily bars in date range (default period = DAILY). */
    public List<KLineBar> query(String code, Market market, LocalDate from, LocalDate to) {
        return query(code, market, Period.DAILY, from, to);
    }

    /** Query bars in date range for a given period. Returns empty list if file doesn't exist.
     *  <p>只读取日期范围内的记录，不做全文件读取。二分搜索定位于O(log n)。 */
    public List<KLineBar> query(String code, Market market, Period period,
                                LocalDate from, LocalDate to) {
        return query(code, market, period, from, to, false, false);
    }

    /** 查询指数 K 线（独立子目录 {@code market/kline/{M}/index/}）。 */
    public List<KLineBar> queryIndex(String code, Market market, Period period,
                                     LocalDate from, LocalDate to) {
        return query(code, market, period, from, to, true, false);
    }

    /** 查询真实价（不做复权转换）— 方案 A 因子推导/迁移专用。 */
    public List<KLineBar> queryRaw(String code, Market market, Period period,
                                   LocalDate from, LocalDate to) {
        return query(code, market, period, from, to, false, true);
    }

    private List<KLineBar> query(String code, Market market, Period period,
                                 LocalDate from, LocalDate to, boolean index, boolean raw) {
        // 2026-11-06：改读 SQLite（quote.db.bars）。原 .bin 二分读逻辑整段退役 ——
        // 两种存储形状不同，必须**整段替换**而不是"顺带兼容"，否则又是一份重复真相。
        List<KLineBar> result = barsOrThrow().query(code, market, period.code(),
            from, to, index);
        if (result.isEmpty()) return List.of();
        // 方案 A：CN 普通股按累计复权因子转前复权（存储为真实价）
        if (!raw && !index && market == Market.CN) {
            result = adjForward(code, result);
        }
        return List.copyOf(result);
    }

    /** 旧二进制实现（保留仅为对照与 .bin 导入；生产路径不再调用）。 */
    private List<KLineBar> queryLegacyBinary(String code, Market market, Period period,
                                 LocalDate from, LocalDate to, boolean index, boolean raw) {
        Path file = filePath(code, market, period, index);
        if (!Files.exists(file)) return List.of();
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            if (size == 0) return List.of();

            int recordSize = detectRecordSize(ch, size);
            if (recordSize == 0) {
                LOG.warn("Unrecognized K-line file format: {} (size={})", file, size);
                return List.of();
            }

            int n = (int) (size / recordSize);
            boolean isV1 = recordSize == RECORD_SIZE_V1;
            int fromDays = (int) from.toEpochDay();
            int toDays = (int) to.toEpochDay();

            // 二分搜索起始记录（只读 4 字节日期）
            int start = binarySearchFile(ch, n, recordSize, fromDays);
            if (start < 0) start = -(start + 1);
            if (start >= n) return List.of();

            // 二分搜索结束记录（exclusive）
            int end = binarySearchFile(ch, n, recordSize, toDays + 1);
            if (end < 0) end = -(end + 1);
            if (start >= end) return List.of();

            // 只读取需要的字节范围
            int count = end - start;
            var buf = ByteBuffer.allocate(count * recordSize);
            if (readFully(ch, buf, (long) start * recordSize) < count * recordSize) {
                LOG.warn("K-line file truncated during read: {} (size={})", file, size);
                return List.of();
            }
            buf.flip();

            List<KLineBar> result = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int offset = i * recordSize;
                LocalDate d = LocalDate.ofEpochDay(buf.getInt(offset));
                BigDecimal amount;
                if (isV1) {
                    amount = BigDecimal.ZERO;
                } else {
                    amount = BigDecimal.valueOf(buf.getDouble(offset + 44));
                }
                result.add(new Bar(d,
                    BigDecimal.valueOf(buf.getDouble(offset + 4)),
                    BigDecimal.valueOf(buf.getDouble(offset + 12)),
                    BigDecimal.valueOf(buf.getDouble(offset + 20)),
                    BigDecimal.valueOf(buf.getDouble(offset + 28)),
                    buf.getLong(offset + 36),
                    amount));
            }
            // 方案 A：CN 普通股按累计复权因子转前复权（存储为真实价）
            if (!raw && !index && market == Market.CN) {
                result = adjForward(code, result);
            }
            return List.copyOf(result);
        } catch (IOException e) {
            LOG.warn("Failed to read kline for {}: {}", code, e.getMessage());
            return List.of();
        } catch (RuntimeException e) {
            // 并发 truncate/收缩导致的 BufferUnderflowException 等 — 不向上抛，按"无数据"降级
            LOG.warn("K-line file changed during read (concurrent writer?): {} — {}", file, e.toString());
            return List.of();
        }
    }

    /** 从 position 起读满 buf（FileChannel.read 不保证一次读满，需循环）。返回实际读入字节数。 */
    private static int readFully(FileChannel ch, ByteBuffer buf, long position) throws IOException {
        int total = 0;
        while (buf.hasRemaining()) {
            int n = ch.read(buf, position + total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    /** 真实价 → 前复权：adjPrice(t) = raw(t) × C(t)/C(最新)。无因子表则原样返回（向后兼容）。 */
    private List<KLineBar> adjForward(String code, List<KLineBar> raw) {
        if (!adjFactorStore.hasFactors(code, Market.CN)) return raw;
        double latest = adjFactorStore.latestFactor(code, Market.CN);
        if (latest <= 0) return raw;
        var out = new ArrayList<KLineBar>(raw.size());
        for (var b : raw) {
            double f = adjFactorStore.factorAt(code, b.date());
            if (f <= 0) { out.add(b); continue; }
            double scale = f / latest;
            out.add(new Bar(b.date(),
                b.open().multiply(java.math.BigDecimal.valueOf(scale)),
                b.high().multiply(java.math.BigDecimal.valueOf(scale)),
                b.low().multiply(java.math.BigDecimal.valueOf(scale)),
                b.close().multiply(java.math.BigDecimal.valueOf(scale)),
                b.volume(), b.amount()));
        }
        return out;
    }

    /** Get latest date for a stock (default period = DAILY). */
    /** 获取最新 K 线日期（默认日线）。 */
    public Optional<LocalDate> latestDate(StockIdentity stock) {
        return latestDate(stock.code(), stock.market(), Period.DAILY);
    }

    /** 获取最新 K 线日期。只读取文件尾部 4 字节。 */
    public Optional<LocalDate> latestDate(String code, Market market, Period period) {
        return barsOrThrow().latest(code, market, period.code(), false);
    }

    private Optional<LocalDate> latestDateLegacy(String code, Market market, Period period) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return Optional.empty();
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            int rs = detectRecordSize(ch, size);
            if (rs == 0 || size == 0) return Optional.empty();
            int n = (int) (size / rs);
            var dateBuf = ByteBuffer.allocate(4);
            if (ch.read(dateBuf, (long) (n - 1) * rs) < 4) return Optional.empty();
            dateBuf.flip();
            return Optional.of(LocalDate.ofEpochDay(dateBuf.getInt()));
        } catch (IOException e) { return Optional.empty(); }
    }

    /** 获取某股票 K 线记录数（仅读文件大小，不加载数据）。 */
    public int recordCount(String code, Market market, Period period) {
        return (int) barsOrThrow().count(code, market, period.code());
    }

    private int recordCountLegacy(String code, Market market, Period period) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return 0;
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            int rs = detectRecordSize(ch, size);
            if (rs == 0) return 0;
            return (int) (size / rs);
        } catch (IOException e) { return 0; }
    }

    /** Get earliest date for a stock (default period = DAILY). */
    public Optional<LocalDate> earliestDate(String code, Market market, Period period) {
        // **必须走库**：旧实现读二进制文件，迁移到 SQLite 后文件不存在 → 恒返回 empty，
        // 而预计算的准入判断是 `earliest.isEmpty() → 跳过`，于是"5,561 只全部被滤掉、0 行因子"
        // （且日志只显示 100% 进度，看不出任何异常）。
        return barsOrThrow().earliest(code, market, period.code(), false);
    }

    private Optional<LocalDate> earliestDateLegacy(String code, Market market, Period period) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return Optional.empty();
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            int rs = detectRecordSize(ch, size);
            if (rs == 0 || size == 0) return Optional.empty();
            var buf = ByteBuffer.allocate(rs);
            if (ch.read(buf) < rs) return Optional.empty();
            buf.flip();
            return Optional.of(LocalDate.ofEpochDay(buf.getInt(0)));
        } catch (IOException e) { return Optional.empty(); }
    }

    /**
     * 检测中间日期缺口（数据完整性）：相邻两个有数据日期之间缺失的交易日。
     *
     * <p>用 {@link TradingCalendar} 判定交易日（跳过周末/节假日）；停牌日无 K 线是
     * 正常的，因此设容差 {@code tolerance}（连续缺失 ≤ tolerance 个交易日不报）。
     * 返回超过容差的缺失交易日列表——供回填 deep 检查与数据体检使用。
     *
     * @param tolerance 连续缺失容差（交易日数）；A 股短停牌 1-5 日常见，默认传 5
     */
    public List<LocalDate> detectGaps(String code, Market market, Period period, int tolerance) {
        var bars = query(code, market, period,
            LocalDate.of(2000, 1, 1), LocalDate.now());
        if (bars.size() < 2) return List.of();
        var gaps = new ArrayList<LocalDate>();
        LocalDate prev = bars.get(0).date();
        for (int i = 1; i < bars.size(); i++) {
            LocalDate d = bars.get(i).date();
            int missing = 0;
            for (LocalDate day = prev.plusDays(1); day.isBefore(d); day = day.plusDays(1)) {
                if (TradingCalendar.isTradingDay(day, market)) missing++;
            }
            if (missing > tolerance) {
                for (LocalDate day = prev.plusDays(1); day.isBefore(d); day = day.plusDays(1)) {
                    if (TradingCalendar.isTradingDay(day, market)) gaps.add(day);
                }
            }
            prev = d;
        }
        return gaps;
    }

    /** Count bars for a stock (default period = DAILY). */
    public long count(StockIdentity stock) {
        return count(stock.code(), stock.market(), Period.DAILY);
    }

    public long count(String code, Market market, Period period) {
        return barsOrThrow().count(code, market, period.code());
    }

    private long countLegacy(String code, Market market, Period period) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return 0;
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            int rs = detectRecordSize(ch, size);
            return rs == 0 ? 0 : size / rs;
        } catch (IOException e) { return 0; }
    }

    // ── Write ───────────────────────────────────────────

    /** Upsert daily bars (default CN market). */
    public int upsert(List<? extends KLineBar> bars, String code) {
        return upsert(bars, code, Market.CN, Period.DAILY);
    }

    /** Upsert daily bars. */
    public int upsert(List<? extends KLineBar> bars, String code, Market market) {
        return upsert(bars, code, market, Period.DAILY);
    }

    /**
     * Upsert bars: merge with existing, deduplicate by date, write sorted.
     * Always writes V2 (56-byte) format.
     *
     * <p>Fast path: when all incoming bars are strictly newer than the file tail,
     * append directly (O(new) instead of O(file)). Otherwise falls back to a
     * full read-merge-rewrite (backfill / corrections / V1 migration).
     * All writes are serialized per-file (JVM lock + FileChannel lock) so
     * concurrent collectors/backfills cannot tear or lose data.
     */
    public int upsert(List<? extends KLineBar> bars, String code, Market market, Period period) {
        return upsert(bars, code, market, period, false);
    }

    /** 写入指数 K 线（独立子目录，与股票文件互不干扰）。 */
    public int upsertIndex(List<? extends KLineBar> bars, String code, Market market, Period period) {
        return upsert(bars, code, market, period, true);
    }

    private int upsert(List<? extends KLineBar> barsIn, String code, Market market, Period period,
                       boolean index) {
        if (barsIn == null || barsIn.isEmpty()) return 0;
        // **校验必须留在写路径上**：这些闸门原本嵌在二进制写逻辑里，换存储时要显式搬过来，
        // 否则"换成 SQLite"会静默放开成交量上限与假期脏数据（KlineStoreTest 抓到的）。
        var incoming = dedupSorted(sanitize(barsIn, code, market,
            periodVolumeCap(index ? INDEX_MAX_VOLUME
                    : (market == Market.CN ? CN_MAX_VOLUME : US_HK_MAX_VOLUME), period)));
        if (incoming.isEmpty()) return 0;
        // **成交量单位归一（2026-11-06）**：主板/创业板上游返回「手」，科创板部分行返回「股」。
        // 单位混用会让跨板块的量比/均量、以及任何 volume 口径的因子错 100 倍。
        // 判据用 `amt`（成交额，元）反推：amt/(v×均价) ≈ 100 → 手；≈ 1 → 股（需 ÷100）。
        // 这是**确定性判定**，不是邻域中位数那种启发式（历史 KLineVolumeFix 的做法）。
        List<KLineBar> normalized = normalizeVolumeUnit(incoming);
        if (normalized.isEmpty()) return 0;

        // 2026-11-06：写进 SQLite（主键去重 = 幂等），不再整文件重写。
        // **返回值沿用原契约**：返回该 (code, period) 合并后的总条数，不是本次写入条数 ——
        // 采集链按总数判断"这只票到底有多少根"，改成写入数会静默改变上游统计口径。
        barsOrThrow().upsert(normalized, code, market, period.code(), index);
        return (int) barsOrThrow().count(code, market, period.code(), index);
    }

    /** 旧二进制实现（保留仅为 .bin 导入工具与对照测试）。 */
    private int upsertLegacy(List<? extends KLineBar> bars, String code, Market market, Period period,
                       boolean index) {
        if (bars.isEmpty()) return 0;
        Path file = filePath(code, market, period, index);
        try {
            Files.createDirectories(file.getParent());
        } catch (IOException e) {
            LOG.error("Failed to create kline dir for {}: {}", code, e.getMessage());
            return 0;
        }

        Object jvmLock = fileLocks.computeIfAbsent(file, k -> new Object());
        synchronized (jvmLock) {
            // 跨进程锁 + 读写同一 channel，避免并发撕裂/丢数据
            try (var ch = FileChannel.open(file, StandardOpenOption.CREATE,
                    StandardOpenOption.READ, StandardOpenOption.WRITE);
                 var lock = ch.lock()) {
                long size = ch.size();
                var incoming = dedupSorted(sanitize(bars, code, market,
                    periodVolumeCap(index ? INDEX_MAX_VOLUME : (market == Market.CN ? CN_MAX_VOLUME : US_HK_MAX_VOLUME), period)));
                if (incoming.isEmpty()) return 0;

                if (size == 0) {
                    // 新文件 — 直接写 V2
                    var buf = ByteBuffer.allocate(incoming.size() * RECORD_SIZE);
                    for (var b : incoming) writeRecord(buf, b, true);
                    buf.flip();
                    writeFully(ch, buf, 0);
                    return incoming.size();
                }

                int rs = detectRecordSize(ch, size);
                if (rs == 0) {
                    // 无法识别的格式（含 616 歧义且内容无法判定）— 不覆盖，保护已有数据
                    LOG.error("Refusing to write unrecognized kline format: {} (size={})", file, size);
                    return 0;
                }

                int n = (int) (size / rs);
                boolean isV1 = rs == RECORD_SIZE_V1;
                LocalDate tailDate = readDateAt(ch, rs, n - 1);

                var appended = incoming.stream()
                    .filter(b -> b.date().isAfter(tailDate))
                    .toList();

                if (appended.size() == incoming.size() && !isV1) {
                    // 快路径：全部为尾部新增 — 直接追加，O(new)
                    var buf = ByteBuffer.allocate(appended.size() * RECORD_SIZE);
                    for (var b : appended) writeRecord(buf, b, true);
                    buf.flip();
                    writeFully(ch, buf, size);
                    return n + appended.size();
                }

                // 慢路径：回填/覆盖/迁移 — 读全部 + 合并 + 重写 V2
                var existing = readAll(ch, n, rs);
                var merged = new TreeMap<LocalDate, KLineBar>();
                for (var b : existing) merged.put(b.date(), b);
                for (var b : incoming) merged.put(b.date(), b);
                return writeAll(ch, merged.values());
            } catch (IOException e) {
                LOG.error("Failed to write kline for {}: {}", code, e.getMessage(), e);
                return 0;
            }
        }
    }

    /** 按日期排序 + 去重（同日期保留传入列表中靠后的）。 */

    /**
     * 把成交量统一成「手」。
     *
     * <p>规则：同时有量（v>0）和成交额（amt>0）时，算 `r = amt / (v × 均价)`。
     * `r ≈ 100` → 已经是手，保留；`r ≈ 1` → 是股，÷100。
     * 其它情况（r 既不接近 1 也不接近 100）**不动** —— 宁可留着异常让人查，
     * 也不要静默按猜测改数字。
     */
    private List<KLineBar> normalizeVolumeUnit(List<? extends KLineBar> bars) {
        int fixed = 0;
        var out = new ArrayList<KLineBar>(bars.size());
        for (KLineBar b : bars) {
            long v = b.volume();
            double amt = b.amount() == null ? 0 : b.amount().doubleValue();
            double mid = (b.high().doubleValue() + b.low().doubleValue()) / 2.0;
            if (v > 0 && amt > 0 && mid > 0) {
                double r = amt / (v * mid);
                if (r > 0.5 && r < 2.0) {                 // 量以「股」计 → 换成「手」
                    out.add(new Bar(b.date(), b.open(), b.high(), b.low(), b.close(),
                        v / 100, b.amount()));
                    fixed++;
                    continue;
                }
            }
            out.add(b);
        }
        if (fixed > 0) {
            LOG.info("成交量单位归一：{} 根由「股」转「手」", fixed);
        }
        return out;
    }

    private static List<KLineBar> dedupSorted(List<? extends KLineBar> bars) {
        var map = new TreeMap<LocalDate, KLineBar>();
        for (var b : bars) map.put(b.date(), b);
        return List.copyOf(map.values());
    }

    /**
     * 写入质量闸 — 防任意数据源污染（2026-08 事故复盘）：
     * <ul>
     *   <li>周末 bar：TDX/TickFlow 等源曾把"下一交易日数据"标成周六日，三市场周末均休市</li>
     *   <li>垃圾 volume：int32 误读 float32 曾产生 ~1.2e9 手。
     *       阈值按市场区分（修复）：CN 单位是"手"（真实日成交恒 &lt; 1 亿手）；
     *       US/HK 单位是"股"（NVDA/TSLA 等日成交常超 1 亿股），旧闸门会静默丢弃
     *       美股/港股高成交量 bar，导致 K 线缺 bar、均线/动量失真</li>
     *   <li>非法日期：epoch 0（1970-01-01）等空 bar</li>
     *   <li>CN 显式假日：2021-2029 编表内的休市日（节假日行曾是 2026-07 前的历史污染源，
     *       如 2024-04-04/02-09 各约 900 只股票的"周线值改日期"行 — 2026-10-19 起硬闸）</li>
     * </ul>
     * 被丢弃的 bar 计数并降级日志（仅首个 + 总数），不阻断合法写入。
     */
    /** 指数成交量 = 成分股合计，日常可达数十亿手 — 上限放宽至千亿挡垃圾。 */
    private static final long INDEX_MAX_VOLUME = 1_000_000_000_000L;
    private static final long CN_MAX_VOLUME = 100_000_000L;
    private static final long US_HK_MAX_VOLUME = 10_000_000_000L;

    private List<KLineBar> sanitize(List<? extends KLineBar> bars, String code, Market market) {
        long maxVolume = market == Market.CN ? CN_MAX_VOLUME : US_HK_MAX_VOLUME;
        return sanitize(bars, code, market, maxVolume);
    }

    /**
     * 聚合周期成交量上限 = 单日上限 × 区间最大交易日数。
     *
     * <p>周/月线 bar 的成交量是区间<b>累计</b>值（周 ≤5 个交易日、月 ≤23 个）——
     * 若沿用单日上限，高成交股票（如 688981 单日 ~4e7、月累计 ~4e8）的周/月线会被
     * 静默整批丢弃（2026-10-19 重建时发现：月线 76/76、周线 195/317 被丢）。
     * 垃圾量级（~1.2e9）仍会被日线闸拦截，聚合行按比例放宽。
     */
    private static long periodVolumeCap(long dailyCap, Period period) {
        return switch (period) {
            case WEEKLY -> dailyCap * 6;
            case MONTHLY -> dailyCap * 26;
            default -> dailyCap;
        };
    }

    private List<KLineBar> sanitize(List<? extends KLineBar> bars, String code, Market market,
                                    long maxVolume) {
        var keep = new ArrayList<KLineBar>(bars.size());
        LocalDate today = LocalDate.now();
        int dropped = 0;
        for (var b : bars) {
            if (b.date() == null || b.date().getDayOfWeek().getValue() >= 6
                    || b.date().isAfter(today)) {
                dropped++;
            } else if (b.volume() < 0 || b.volume() >= maxVolume) {
                dropped++;
            } else if (market == Market.CN
                    && TradingCalendar.isExplicitHoliday(b.date(), Market.CN)) {
                // 节假日行（如 2024-04-04 清明）：数值常是"周线值 + 日期偏移"的错位数据，
                // 复权读路径再叠加因子 → 假暴跌/暴涨，滚动窗口因子被扭曲。硬闸拦截。
                dropped++;
            } else {
                keep.add(b);
            }
        }
        if (dropped > 0) {
            LOG.warn("Kline sanitize dropped {} of {} bars for {} (weekend/holiday/garbage-volume/invalid-date)",
                    dropped, bars.size(), code);
        }
        return keep;
    }

    /** 读取第 index 条记录的 4 字节日期（index 从 0 起）。 */
    private static LocalDate readDateAt(FileChannel ch, int recordSize, int index) throws IOException {
        var dateBuf = ByteBuffer.allocate(4);
        ch.read(dateBuf, (long) index * recordSize);
        dateBuf.flip();
        return LocalDate.ofEpochDay(dateBuf.getInt());
    }

    /** 读全部记录为 KLineBar 列表（V1/V2 兼容解析）。调用方需持有文件锁。 */
    private static List<KLineBar> readAll(FileChannel ch, int n, int recordSize) throws IOException {
        var buf = ByteBuffer.allocate(n * recordSize);
        readFully(ch, buf, 0);
        buf.flip();
        boolean isV1 = recordSize == RECORD_SIZE_V1;
        var result = new ArrayList<KLineBar>(n);
        for (int i = 0; i < n; i++) {
            int offset = i * recordSize;
            LocalDate d = LocalDate.ofEpochDay(buf.getInt(offset));
            BigDecimal amount;
            if (isV1) {
                amount = BigDecimal.ZERO;
            } else {
                amount = BigDecimal.valueOf(buf.getDouble(offset + 44));
            }
            result.add(new Bar(d,
                BigDecimal.valueOf(buf.getDouble(offset + 4)),
                BigDecimal.valueOf(buf.getDouble(offset + 12)),
                BigDecimal.valueOf(buf.getDouble(offset + 20)),
                BigDecimal.valueOf(buf.getDouble(offset + 28)),
                buf.getLong(offset + 36),
                amount));
        }
        return List.copyOf(result);
    }

    /**
     * 全量重写（TRUNCATE 语义），返回写入条数。调用方需持有文件锁。
     *
     * <p>为什么不用 tmp+rename 原子替换：跨进程互斥依赖 FileChannel.lock（按 inode），
     * rename 替换后锁指向已分离的旧 inode，另一进程获得的是新 inode 的无锁访问 —
     * 锁协议失效。保持同一 inode 的 truncate+write 是正确的；此处补 force()
     * 把崩溃窗口从"任意半截"缩小到"截断与写之间"（同目录同 inode，数据可重建）。
     */
    private static int writeAll(FileChannel ch, Collection<KLineBar> bars) throws IOException {
        var buf = ByteBuffer.allocate(bars.size() * RECORD_SIZE);
        for (var b : bars) writeRecord(buf, b, true);
        buf.flip();
        ch.truncate(0);
        writeFully(ch, buf, 0);
        ch.force(true);  // fsync — 慢路径（回填/迁移/纠错）可接受代价
        return bars.size();
    }

    /** 从 position 起写满 buf（FileChannel.write 不保证一次写完，需循环）。 */
    private static void writeFully(FileChannel ch, ByteBuffer buf, long position) throws IOException {
        while (buf.hasRemaining()) {
            int written = ch.write(buf, position);
            if (written <= 0) break;
            position += written;
        }
    }

    // ── Migration ───────────────────────────────────────

    // ── Internal ────────────────────────────────────────

    /** Resolve file path with period suffix. Period.DAILY → no suffix. */
    public Path filePath(String code, Market market, Period period) {
        return filePath(code, market, period, false);
    }

    /** Resolve file path — index=true 时进入指数子目录。 */
    public Path filePath(String code, Market market, Period period, boolean index) {
        return baseDir.resolve(market.name())
            .resolve(index ? INDEX_SUBDIR : "")
            .resolve(code + period.suffix + ".bin");
    }

    /**
     * Detect record size from file size. Returns 0 if unrecognized.
     *
     * <p>44 与 56 的最小公倍数为 616 —— 尺寸同时被两者整除（616 的倍数）时无法仅凭
     * 尺寸区分 V1/V2，此时按文件内容判别：V1 记录间距 44、V2 间距 56，读取候选
     * 日期偏移，验证哪种间距构成"合法升序日期序列"（见 {@link #disambiguate}）。
     * 两种假设都无法成立时返回 0（拒绝读写，保护数据）。
     */
    private static int detectRecordSize(FileChannel ch, long fileSize) throws IOException {
        boolean v2 = fileSize % RECORD_SIZE == 0;
        boolean v1 = fileSize % RECORD_SIZE_V1 == 0;
        if (v2 && !v1) return RECORD_SIZE;
        if (v1 && !v2) return RECORD_SIZE_V1;
        if (v1 && v2) return disambiguate(ch, fileSize);  // 616 倍数歧义 — 按内容判定
        return 0;
    }

    /**
     * 616 倍数歧义判定：V1 记录间距 44B、V2 间距 56B。
     * 各取 4 个候选日期偏移，能构成"合法日期区间内的严格升序"者为真；
     * 两者皆真/皆假 → 返回 0（保守拒绝，防止混写损坏数据）。
     */
    private static int disambiguate(FileChannel ch, long fileSize) throws IOException {
        boolean v1ok = plausibleDates(ch, fileSize, new int[] {0, 44, 88, 132});
        boolean v2ok = plausibleDates(ch, fileSize, new int[] {0, 56, 112, 168});
        if (v1ok != v2ok) return v1ok ? RECORD_SIZE_V1 : RECORD_SIZE;
        return 0;
    }

    /** 校验给定偏移处是否是一串合法升序的 epoch-day 日期。 */
    private static boolean plausibleDates(FileChannel ch, long fileSize, int[] offsets) throws IOException {
        int prev = -1;
        for (int off : offsets) {
            if ((long) off + 4 > fileSize) return false;
            var dateBuf = ByteBuffer.allocate(4);
            if (ch.read(dateBuf, off) < 4) return false;
            dateBuf.flip();
            int days = dateBuf.getInt();
            // 合法日期区间：1970-01-01(0) ~ 2200-01-01(83997)，且严格升序
            if (days <= prev || days < 0 || days > 100_000) return false;
            prev = days;
        }
        return true;
    }

    /**
     * 文件内二分搜索：在已打开的 FileChannel 上随机读取 4 字节日期做搜索。
     * 只读取 log₂(n) 次 × 4 字节，不加载全文件。
     */
    private static int binarySearchFile(FileChannel ch, int n, int recordSize, int targetDays) throws IOException {
        int lo = 0, hi = n - 1;
        var dateBuf = ByteBuffer.allocate(4);
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            dateBuf.clear();
            ch.read(dateBuf, (long) mid * recordSize);
            dateBuf.flip();
            int midDays = dateBuf.getInt();
            if (midDays < targetDays) lo = mid + 1;
            else if (midDays > targetDays) hi = mid - 1;
            else return mid;
        }
        return -(lo + 1);
    }

    private static void writeRecord(ByteBuffer buf, KLineBar b, boolean includeAmount) {
        buf.putInt((int) b.date().toEpochDay());
        buf.putDouble(b.open().doubleValue());
        buf.putDouble(b.high().doubleValue());
        buf.putDouble(b.low().doubleValue());
        buf.putDouble(b.close().doubleValue());
        buf.putLong(b.volume());
        buf.putDouble(includeAmount ? b.amount().doubleValue() : 0.0);
        buf.putFloat(0f); // reserved
    }

}
