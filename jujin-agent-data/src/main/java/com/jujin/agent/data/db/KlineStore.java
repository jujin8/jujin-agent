package com.jujin.agent.data.db;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.data.TradingCalendar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

/**
 * K 线存储 —— **唯一实现在 SQLite**（{@code quote.db.bars}），一支股票一份行集。
 *
 * <h2>历史</h2>
 * 2026-11-06 之前是"每股一个定长二进制文件"（{@code 600519.bin}，56 字节/记录）。
 * 迁到 SQLite 后，旧的二进制读写、`.bin` 路径拼接、文件锁、V1/V2 记录长度探测
 * 全部退场 —— 它们已经没有调用方，留着只会让后来人以为还有第二条读写路径。
 * 磁盘上可能仍有历史 `.bin` 文件，但**系统不再读它们**；要清理用
 * {@link StoragePaths#klineFile} 定位（只有迁移/清理工具会用到）。
 *
 * <p>{@code bars} 主键是 {@code (code, period, is_index, d)}：周/月线与指数
 * 各占独立行集，不再靠文件名后缀区分。
 */
public final class KlineStore {

    private static final Logger LOG = LoggerFactory.getLogger(KlineStore.class);

    /** K 线周期 —— SQLite {@code bars.period} 的取值。 */
    public enum Period {
        DAILY("D"),
        WEEKLY("W"),
        MONTHLY("M");

        /** SQLite `bars.period` 取值 —— 存储里的语义编码（不再是文件名后缀）。 */
        final String code;

        Period(String code) { this.code = code; }

        public String code() { return code; }
    }

    /** 复权因子存储（方案 A）：K 线存真实价，读取时按累计因子转前复权。 */
    private final AdjFactorStore adjFactorStore;

    /** SQLite 存储（quote.db.bars）—— 唯一读写路径。 */
    private final QuoteBars bars;

    /**
     * 自足构造（测试/工具）：在 dataDir 下自建 {@code quote.db} 并迁移建表。
     *
     * <p>生产走容器注入（{@code PublicDatabases} 统一持有连接池）；
     * 这条只为"不想搭一整套容器"的调用方留，语义与生产一致（同一个库、同一套 schema）。
     */
    public KlineStore(Path baseDir) {
        this(openQuoteBars(baseDir));
    }

    /**
     * 同上，但复权因子由调用方给（共用实例时用它；两条连接会各开一个
     * {@code quote.db}，写不共享缓存 —— 能用单参构造就别用这个）。
     */
    public KlineStore(Path baseDir, AdjFactorStore adjFactorStore) {
        this.adjFactorStore = adjFactorStore;
        this.bars = openQuoteBars(baseDir);
    }

    private static QuoteBars openQuoteBars(Path baseDir) {
        Path file = baseDir.resolve(StoragePaths.DB_QUOTE);
        try {
            java.nio.file.Files.createDirectories(file.getParent());
        } catch (java.io.IOException ignored) { }
        var db = com.jujin.freeway.db.Database.create(com.jujin.freeway.db.PoolConfig.defaults(
            StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
        return new QuoteBars(db);
    }

    /** 单参构造：K 线与复权因子共用同一个 {@link QuoteBars}（与生产一致）。 */
    private KlineStore(QuoteBars bars) {
        this.bars = bars;
        this.adjFactorStore = new AdjFactorStore(bars);
    }

    @Inject
    public KlineStore(AdjFactorStore adjFactorStore, QuoteBars bars) {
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


    /** 获取某股票 K 线记录数（仅读文件大小，不加载数据）。 */
    public int recordCount(String code, Market market, Period period) {
        return (int) barsOrThrow().count(code, market, period.code());
    }


    /** Get earliest date for a stock (default period = DAILY). */
    public Optional<LocalDate> earliestDate(String code, Market market, Period period) {
        // **必须走库**：旧实现读二进制文件，迁移到 SQLite 后文件不存在 → 恒返回 empty，
        // 而预计算的准入判断是 `earliest.isEmpty() → 跳过`，于是"5,561 只全部被滤掉、0 行因子"
        // （且日志只显示 100% 进度，看不出任何异常）。
        return barsOrThrow().earliest(code, market, period.code(), false);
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

    /** 指数 K 线根数（is_index=1）—— 指数与股票同表、不同行集。 */
    public long countIndex(String code, Market market, Period period) {
        return barsOrThrow().count(code, market, period.code(), true);
    }

    /** Upsert daily bars (default CN market). */
    public int upsert(List<? extends KLineBar> bars, String code) {
        return upsert(bars, code, Market.CN, Period.DAILY);
    }

    /** Upsert daily bars. */
    public int upsert(List<? extends KLineBar> bars, String code, Market market) {
        return upsert(bars, code, market, Period.DAILY);
    }

    /**
     * 写入 K 线 —— 校验、单位归一后进 SQLite（主键去重，天然幂等）。
     *
     * <p>返回**合并后该 (code, period) 的总条数**，不是本次写入条数：
     * 采集链按总数判断"这只票到底有多少根"，改成写入数会静默改变上游统计口径。
     */
    public int upsert(List<? extends KLineBar> bars, String code, Market market, Period period) {
        return upsert(bars, code, market, period, false);
    }

    /** 写入指数 K 线 —— 与股票是同一张表里的两组行（{@code is_index=1}），互不覆盖。 */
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

    /** 按日期排序 + 去重（同日期保留传入列表中靠后的）。 */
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
}
