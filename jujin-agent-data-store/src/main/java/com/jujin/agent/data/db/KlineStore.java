package com.jujin.agent.data.db;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.StoragePaths;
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
        DAILY(""),
        WEEKLY("_W"),
        MONTHLY("_M");

        final String suffix;
        Period(String s) { suffix = s; }
    }

    /** 指数 K 线子目录 — 指数与股票严格分离，指数只作收益基准，不进交易宇宙。 */
    public static final String INDEX_SUBDIR = "index";

    private final Path baseDir;

    /** 同一 JVM 内按文件粒度的写锁 — 跨进程由 FileChannel.lock() 承担。 */
    private final java.util.concurrent.ConcurrentHashMap<Path, Object> fileLocks =
        new java.util.concurrent.ConcurrentHashMap<>();

    public KlineStore(@Inject("appDir") Path baseDir) {
        this.baseDir = baseDir.resolve(StoragePaths.MARKET_KLINE);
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
        return query(code, market, period, from, to, false);
    }

    /** 查询指数 K 线（独立子目录 {@code market/kline/{M}/index/}）。 */
    public List<KLineBar> queryIndex(String code, Market market, Period period,
                                     LocalDate from, LocalDate to) {
        return query(code, market, period, from, to, true);
    }

    private List<KLineBar> query(String code, Market market, Period period,
                                 LocalDate from, LocalDate to, boolean index) {
        Path file = filePath(code, market, period, index);
        if (!Files.exists(file)) return List.of();
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            if (size == 0) return List.of();

            int recordSize = detectRecordSize(size);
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
            ch.read(buf, (long) start * recordSize);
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
            return List.copyOf(result);
        } catch (IOException e) {
            LOG.warn("Failed to read kline for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    /** Get latest date for a stock (default period = DAILY). */
    /** 获取最新 K 线日期（默认日线）。 */
    public Optional<LocalDate> latestDate(StockIdentity stock) {
        return latestDate(stock.code(), stock.market(), Period.DAILY);
    }

    /** 获取最新 K 线日期。只读取文件尾部 4 字节。 */
    public Optional<LocalDate> latestDate(String code, Market market, Period period) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return Optional.empty();
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            int rs = detectRecordSize(size);
            if (rs == 0 || size == 0) return Optional.empty();
            int n = (int) (size / rs);
            var dateBuf = ByteBuffer.allocate(4);
            ch.read(dateBuf, (long) (n - 1) * rs);
            dateBuf.flip();
            return Optional.of(LocalDate.ofEpochDay(dateBuf.getInt()));
        } catch (IOException e) { return Optional.empty(); }
    }

    /** 获取某股票 K 线记录数（仅读文件大小，不加载数据）。 */
    public int recordCount(String code, Market market, Period period) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return 0;
        try {
            long size = Files.size(file);
            int rs = detectRecordSize(size);
            if (rs == 0) return 0;
            return (int) (size / rs);
        } catch (IOException e) { return 0; }
    }

    /** Get earliest date for a stock (default period = DAILY). */
    public Optional<LocalDate> earliestDate(String code, Market market, Period period) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return Optional.empty();
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            int rs = detectRecordSize(size);
            if (rs == 0 || size == 0) return Optional.empty();
            var buf = ByteBuffer.allocate(rs);
            ch.read(buf);
            buf.flip();
            return Optional.of(LocalDate.ofEpochDay(buf.getInt(0)));
        } catch (IOException e) { return Optional.empty(); }
    }

    /** Count bars for a stock (default period = DAILY). */
    public long count(StockIdentity stock) {
        return count(stock.code(), stock.market(), Period.DAILY);
    }

    public long count(String code, Market market, Period period) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return 0;
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            int rs = detectRecordSize(size);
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

    private int upsert(List<? extends KLineBar> bars, String code, Market market, Period period,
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
                var incoming = dedupSorted(bars);
                if (incoming.isEmpty()) return 0;

                if (size == 0) {
                    // 新文件 — 直接写 V2
                    var buf = ByteBuffer.allocate(incoming.size() * RECORD_SIZE);
                    for (var b : incoming) writeRecord(buf, b, true);
                    buf.flip();
                    ch.write(buf, 0);
                    return incoming.size();
                }

                int rs = detectRecordSize(size);
                if (rs == 0) {
                    // 无法识别的格式 — 不覆盖，保护已有数据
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
                    ch.write(buf, size);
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
    private static List<KLineBar> dedupSorted(List<? extends KLineBar> bars) {
        var map = new TreeMap<LocalDate, KLineBar>();
        for (var b : bars) map.put(b.date(), b);
        return List.copyOf(map.values());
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
        ch.read(buf, 0);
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

    /** 全量重写（TRUNCATE 语义），返回写入条数。调用方需持有文件锁。 */
    private static int writeAll(FileChannel ch, Collection<KLineBar> bars) throws IOException {
        var buf = ByteBuffer.allocate(bars.size() * RECORD_SIZE);
        for (var b : bars) writeRecord(buf, b, true);
        buf.flip();
        ch.truncate(0);
        ch.write(buf, 0);
        return bars.size();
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

    /** Detect record size from file size. Returns 0 if unrecognized. */
    private static int detectRecordSize(long fileSize) {
        if (fileSize % RECORD_SIZE == 0) return RECORD_SIZE;
        if (fileSize % RECORD_SIZE_V1 == 0) return RECORD_SIZE_V1;
        return 0;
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
