package com.jujin.agent.quant;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.FundamentalsRefreshService;
import com.jujin.agent.data.DatedLine;
import com.jujin.agent.data.db.AdjFactorStore;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.ConsensusCache;
import com.jujin.agent.data.db.MarginCache;
import com.jujin.agent.data.db.ValuationCache;
import com.jujin.freeway.ioc.annotation.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 客观因子引擎 — 从本地缓存一次性算出 {@link StockFactors}(各因子 0-100 强度)。
 *
 * <p><strong>预处理 Step 1（策略因子）</strong>：本类所有因子都是原始 K 线 + 基本面的纯数学变换，
 * 不依赖策略权重/截面排名/组合状态。计算结果写入 {@link com.jujin.agent.data.db.PrecomputedFactorStore}，
 * 回测不重复计算。如需新增因子，请确保它只依赖已有入参（{@code bars, fundLines}）
 * 或现有 cache（newsCache/fundFlowCache 等），不要引入策略层概念。
 *
 * <p>三种投资哲学共享同一份因子;因子强度保持客观(越高=该因子越显著),
 * "好/坏"由哲学用符号决定。所有输入均来自现有数据层,无新增网络依赖。
 *
 * <p>强度归一化区间基于 A 股实际分布经验值:
 * <pre>
 *   PE:  [5, 40]   → 0-100  (越高越贵)
 *   PB:  [0.5, 5]  → 0-100  (越高越贵)
 *   PS:  [0.3, 5]  → 0-100  (越高越贵, 市销率偏低因营收基数大)
 *   ROE: [0, 40%]  → 0-100  (越高越好, 40%封顶=A股高ROE上限)
 *   毛利率: [0, 60%] → 0-100 (60%封顶=高毛利消费/医药)
 *   净利率: [0, 40%] → 0-100
 *   负债率: [0, 100%]→ 0-100 (越高杠杆越大)
 *   流动比: [0, 3]   → 0-100
 *   EPS增长: [-50%, +50%] → 0-100
 *   营收增长: 同上
 *   动量(半年收益): [-30%, +50%] → 0-100
 *   资金流: 近5日主力方向 → 0-100 (全流入=100, 全流出=0)
 *   股息率: [0, 5%] → 0-100 (越高分红越多)
 * </pre>
 *
 * <p>Freeway 约定: 构造函数 {@code @Inject}, 全部经 IoC 装配, 不手动 new。
 */
public final class FactorEngine {

    private static final Logger LOG = LoggerFactory.getLogger(FactorEngine.class);

    /** 限制并发 H2 查询数（连接池很小，VT 太多会撑爆）。 */
    private static final java.util.concurrent.Semaphore H2_QUOTA = new java.util.concurrent.Semaphore(
        Math.max(2, Runtime.getRuntime().availableProcessors()));

    /** 所有因子计算需要的最大 K 线根数。新增指标需更多数据时更新此值即可。 */
    private static final int MAX_REQUIRED_BARS = 250;  // roadmapStage 需要最多

    /** 从 MAX_REQUIRED_BARS 推导的日历日回看窗口。250 交易日 ≈ 365 日历日。 */
    private static final int LOOKBACK_CALENDAR_DAYS = MAX_REQUIRED_BARS * 2;  // 500天，含周末假日余量

    private final KlineStore klineStore;
    private final FinDataStore finDataStore;
    private final FundamentalsRefreshService fundamentalsRefreshService;
    private final AdjFactorStore adjFactorStore;
    private final ConsensusCache consensusCache;
    private final MarginCache marginCache;
    private final ValuationCache valuationCache;

    @Inject
    public FactorEngine(KlineStore klineStore,
                        FinDataStore finDataStore,
                        FundamentalsRefreshService fundamentalsRefreshService,
                        AdjFactorStore adjFactorStore,
                        ConsensusCache consensusCache,
                        MarginCache marginCache,
                        ValuationCache valuationCache) {
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.fundamentalsRefreshService = fundamentalsRefreshService;
        this.adjFactorStore = adjFactorStore;
        this.consensusCache = consensusCache;
        this.marginCache = marginCache;
        this.valuationCache = valuationCache;
    }

    /**
     * 设为 true 时该线程的所有因子仅用本地缓存数据，不发起网络请求（预计算/回测补算用）。
     *
     * <p>ThreadLocal 而非全局标志（修复）：FactorEngine 是 IoC 单例，两个并发回测补算
     * 共享同一实例 — 全局 volatile 下 A 的 finally setCacheOnly(false) 会把 B 的补算
     * 切回非缓存模式，B 可能触发 FundamentalsRefreshService.ensureFresh 网络调用，
     * 破坏"回测零网络"契约。compute 在调用线程内同步执行，ThreadLocal 语义安全。
     */
    private final ThreadLocal<Boolean> cacheOnlyLocal = ThreadLocal.withInitial(() -> Boolean.FALSE);
    public void setCacheOnly(boolean v) { cacheOnlyLocal.set(v); }

    /** 算某股票在 asOf 时点的全部客观因子强度。 */
    public StockFactors compute(StockIdentity stock, LocalDate asOf) {
        var bars = klineStore.query(stock.code(), Market.CN, KlineStore.Period.DAILY,
            asOf.minusDays(LOOKBACK_CALENDAR_DAYS), asOf);
        var fundLines = finDataStore.queryHistory(stock.code(), asOf, 90, 16);
        // cacheOnly 契约：预计算/回测补算只用本地缓存，不发网络请求
        if (!cacheOnlyLocal.get()) fundamentalsRefreshService.ensureFresh(stock.code());

        WindowStats stats = null;
        double[] closeArr = null, highArr = null, lowArr = null, volArr = null;
        long[] dayArr = null;
        if (bars != null && !bars.isEmpty()) {
            int m = bars.size();
            closeArr = new double[m]; highArr = new double[m]; lowArr = new double[m]; volArr = new double[m];
            dayArr = new long[m];
            for (int i = 0; i < m; i++) {
                var b = bars.get(i);
                closeArr[i] = b.close().doubleValue();
                highArr[i] = b.high().doubleValue();
                lowArr[i] = b.low().doubleValue();
                volArr[i] = b.volume();
                dayArr[i] = b.date().toEpochDay();
            }
            // 量能股本口径对齐（送转前后股数口径不一，见 rescaleVolumeToSplit）
            volArr = rescaleVolumeToSplit(stock.code(), volArr, dayArr, m, asOf);
            stats = WindowStats.scan(closeArr, highArr, lowArr, volArr, m);
        }
        // 一致预期 / 两融：单股路径直接读本地缓存（预计算路径由 computeBatch 批量预加载）
        var consensusSnaps = consensusCache.querySnapshots(stock.code(), asOf);
        var marginRows = marginCache.query(stock.code(), asOf);
        var valuationRows = valuationCache.query(stock.code(), asOf);
        return computeWithData(stock, asOf, stats, closeArr, highArr, lowArr, volArr, dayArr,
            rawCloseAt(stock.code(), asOf.minusDays(LOOKBACK_CALENDAR_DAYS), asOf),
            parseFundLines(fundLines), consensusSnaps, marginRows, valuationRows);
    }

    /**
     * 送转跳变判定比：单次除权因子跳变超 15% 视为股数变动（10送1.5 及以上）。
     * 纯现金分红（A 股股息率极少超 10%）不动 —— 多数股票恒返回原数组，无影响。
     */
    private static final double SPLIT_JUMP_RATIO = 1.15;

    /**
     * 把窗口内量能缩放到 asOf 日股本口径。
     *
     * <p>背景：K 线前复权只缩放 OHLC，volume 恒为当时股数口径；送股/转增后股数
     * 翻倍，VOLUME/ACCUMULATION/放量类因子会看到虚假放量突破。纯现金分红不改股数，
     * 不参与缩放。实现：从复权变化点还原单次跳变比，只对送转级跳变之后 bar 之前
     * 的量能按累计送转比放大。无送转返回原数组（零分配、零浮点扰动）。
     *
     * @param code      股票代码
     * @param vol       窗口量能（与 dayEpochs 对齐，会被原地修改或整体返回）
     * @param dayEpochs bar 日期（epoch day，升序）
     * @param n         有效长度
     * @param asOf      诊断基准日（只考虑 ≤asOf 的跳变）
     * @return 缩放后的量能（无送转时返回原数组）
     */
    private double[] rescaleVolumeToSplit(String code, double[] vol, long[] dayEpochs, int n,
                                          LocalDate asOf) {
        final java.util.List<AdjFactorStore.FactorPoint> pts;
        try {
            pts = adjFactorStore.points(code);
        } catch (Exception e) {
            return vol;
        }
        if (pts.isEmpty()) return vol;
        // 收集 ≤asOf 的送转跳变（日期升序）：单次比 = 相邻累计因子之比（首点对 1.0）
        var jumpDates = new java.util.ArrayList<LocalDate>();
        var jumpRatios = new java.util.ArrayList<Double>();
        double prev = 1.0;
        for (var p : pts) {
            double cum = p.factor();
            if (cum <= 0) continue;
            double r = prev > 0 ? cum / prev : 1.0;
            prev = cum;
            if (r > SPLIT_JUMP_RATIO && !p.date().isAfter(asOf)) {
                jumpDates.add(p.date());
                jumpRatios.add(r);
            }
        }
        if (jumpDates.isEmpty()) return vol;
        var out = vol.clone();
        for (int i = 0; i < n; i++) {
            LocalDate d = LocalDate.ofEpochDay(dayEpochs[i]);
            double scale = 1.0;
            for (int j = 0; j < jumpDates.size(); j++) {
                if (jumpDates.get(j).isAfter(d)) scale *= jumpRatios.get(j);
            }
            if (scale != 1.0) out[i] = vol[i] * scale;
        }
        return out;
    }

    /**
     * asOf 日真实收盘（未复权，供估值类因子）。
     *
     * <p>复权口径说明：前复权以最新价为基准，历史 asOf 点的 adj 价会被其后每次
     * 分红改写；PE/PB/PS/股息用 adj 价 ÷ 报表值会引入未来股本信息（拆股后历史
     * PE 系统性偏低）。估值必须用当日真实价。缺失回退 adj（行为不变）。
     */
    private double rawCloseAt(String code, LocalDate from, LocalDate asOf) {
        try {
            var rawBars = klineStore.queryRaw(code, Market.CN, KlineStore.Period.DAILY, from, asOf);
            if (rawBars == null || rawBars.isEmpty()) return Double.NaN;
            var last = rawBars.get(rawBars.size() - 1);
            if (last.date().isAfter(asOf)) return Double.NaN;
            double v = last.close().doubleValue();
            return v > 0 ? v : Double.NaN;
        } catch (Exception e) {
            return Double.NaN;
        }
    }

    /**
     * 批量计算 — 加载一次数据，计算多天的因子（预计算用）。
     *
     * <p>和 {@link #compute} 的区别在于 IO 模式：
     * {@code compute} 每天调一次，每次查 K 线和基本面；
     * 而 {@code computeBatch} 一次 IO 加载全量 K 线 + 基本面，
     * 在内存中逐日切片计算。适合预计算场景（5534 只股票 × 500 交易日）。
     *
     * <p>流程：
     * <ol>
     *   <li>一次性加载整段 K 线（回看 400 天保证动量足够数据）</li>
     *   <li>一次性加载基本面（用最后日期查，含全部已发布季报）</li>
     *   <li>按 reportDate 排序基本面备用</li>
     *   <li>逐日调用 {@link #computeWithData}（纯内存运算，无 IO）</li>
     * </ol>
     */
    public Map<LocalDate, StockFactors> computeBatch(StockIdentity stock, List<LocalDate> dates) {
        return computeBatch(stock, dates, null);
    }

    /**
     * 批量计算 — 支持外部传入预加载的基本面 + 一致预期 + 融资融券 + 估值历史。
     *
     * <p>一致预期/两融/估值是<b>逐日采集</b>的数据（见 ConsensusCollector / MarginCollector /
     * ValuationCollector），全市场 5534 只 × 3 路 —— 与基本面同批预加载，避免并发查文件。
     */
    public Map<LocalDate, StockFactors> computeBatch(StockIdentity stock, List<LocalDate> dates,
                                                     List<String> fundLines,
                                                     List<ConsensusCache.Snapshot> consensus,
                                                     List<MarginCache.MarginRecord> margin,
                                                     List<ValuationCache.ValuationRecord> valuation) {
        if (dates.isEmpty()) return Map.of();
        String code = stock.code();
        LocalDate last = dates.get(dates.size() - 1);

        var allBars = klineStore.query(code, Market.CN, KlineStore.Period.DAILY,
            dates.get(0).minusDays(LOOKBACK_CALENDAR_DAYS), last);
        if (allBars == null || allBars.isEmpty()) return Map.of();

        return computeBatch(stock, dates, fundLines, allBars, consensus, margin, valuation);
    }

    /**
     * 批量计算 — 支持外部传入预加载的基本面数据。
     *
     * @param stock       股票
     * @param dates       交易日列表
     * @param fundLines  预加载的基本面数据（code → JSON行列表），null 时自动从 H2 加载
     */
    public Map<LocalDate, StockFactors> computeBatch(StockIdentity stock, List<LocalDate> dates,
                                                      List<String> fundLines) {
        if (dates.isEmpty()) return Map.of();
        String code = stock.code();
        LocalDate first = dates.get(0);
        LocalDate last = dates.get(dates.size() - 1);

        // 1. 一次性加载全量 K 线（回看=MAX_REQUIRED_BARS×2 日历日，保证所有指标有足够数据）
        var allBars = klineStore.query(code, Market.CN, KlineStore.Period.DAILY,
            first.minusDays(LOOKBACK_CALENDAR_DAYS), last);
        if (allBars == null || allBars.isEmpty()) return Map.of();

        return computeBatch(stock, dates, fundLines, allBars);
    }



    /**
     * 批量计算 — 外部传入全量 K 线（无一致预期/两融）。
     */
    public Map<LocalDate, StockFactors> computeBatch(StockIdentity stock, List<LocalDate> dates,
                                                       List<String> fundLines,
                                                       List<KLineBar> allBars) {
        return computeBatch(stock, dates, fundLines, allBars, null, null, null);
    }

    /**
     * 批量计算 — 外部传入全量预加载数据（基本面 + K 线 + 一致预期 + 融资融券）。
     *
     * <p>全市场预计算入口：5534 只股票各自的数据只加载一次（文件/H2），
     * 在内存中逐日切片计算。逐日调用 {@link #computeWithData}（纯内存运算，无前视）。
     */
    public Map<LocalDate, StockFactors> computeBatch(StockIdentity stock, List<LocalDate> dates,
                                                       List<String> fundLines,
                                                       List<KLineBar> allBars,
                                                       List<ConsensusCache.Snapshot> consensus,
                                                       List<MarginCache.MarginRecord> margin,
                                                       List<ValuationCache.ValuationRecord> valuation) {
        if (dates.isEmpty()) return Map.of();
        String code = stock.code();
        LocalDate last = dates.get(dates.size() - 1);

        // 检查 K 线是否足够各指标计算，不足时打一次日志
        checkInsufficientBars(code, allBars.size());

        // 基本面：优先使用外部传入的预加载数据，避免并发查 H2
        List<String> allFundLines = fundLines;
        if (allFundLines == null) {
            try {
                H2_QUOTA.acquire();
                allFundLines = finDataStore.queryHistory(code, last, 90, 32);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Map.of();
            } finally {
                H2_QUOTA.release();
            }
        }

        // 把基本面预解析为 FundLine 对象列表（每股票一次 JSON 解析，逐日二分截断复用）
        var parsedFunds = parseFundLines(allFundLines);

        // 一致预期 / 两融：null 时从本地缓存加载（全市场预计算由调用方批量预加载传入）
        if (consensus == null) consensus = consensusCache.querySnapshots(code, last);
        if (margin == null) margin = marginCache.query(code, last);
        if (valuation == null) valuation = valuationCache.query(code, last);

        // 一次转 double[]（BigDecimal → double，因子计算快 5-10 倍；每股票一次）
        int m = allBars.size();
        double[] closeArr = new double[m], highArr = new double[m], lowArr = new double[m];
        double[] volArr = new double[m];
        for (int i = 0; i < m; i++) {
            var b = allBars.get(i);
            closeArr[i] = b.close().doubleValue();
            highArr[i] = b.high().doubleValue();
            lowArr[i] = b.low().doubleValue();
            volArr[i] = b.volume();
        }

        // 真实价窗口（估值类因子用，与 adj 窗口同范围；缺失则逐日回退 adj）
        List<KLineBar> allRawBars = null;
        try {
            allRawBars = klineStore.queryRaw(code, Market.CN, KlineStore.Period.DAILY,
                dates.get(0).minusDays(LOOKBACK_CALENDAR_DAYS), last);
        } catch (Exception e) {
            LOG.debug("queryRaw failed for {}: {}", code, e.getMessage());
        }

        // 逐日计算（内存操作，无 IO）
        Map<LocalDate, StockFactors> results = new HashMap<>();
        for (LocalDate d : dates) {
            try {
                // 截至 d 日的 bar 数（二分，避免未来信息）
                int n = filterBarsUpToIndex(allBars, d);
                if (n == 0) continue;

                long[] daySlice = new long[n];
                for (int i = 0; i < n; i++) daySlice[i] = allBars.get(i).date().toEpochDay();

                // 量能股本口径对齐（逐日拷贝后缩放，共享数组不动）
                double[] volSlice = Arrays.copyOf(volArr, n);
                volSlice = rescaleVolumeToSplit(code, volSlice, daySlice, n, d);

                // 一次扫描窗口统计（全部 K 线因子共享，替代逐因子重复扫描）
                WindowStats stats = WindowStats.scan(closeArr, highArr, lowArr, volSlice, n);

                // 当日真实收盘（估值用；缺失回退 adj）
                double rawClose = Double.NaN;
                if (allRawBars != null && !allRawBars.isEmpty()) {
                    int rn = filterBarsUpToIndex(allRawBars, d);
                    if (rn > 0) {
                        var rb = allRawBars.get(rn - 1);
                        double v = rb.close().doubleValue();
                        if (v > 0) rawClose = v;
                    }
                }
                // 过滤到 d 日可用的基本面（考虑 90 天发布延迟，内存二分截断，无 JSON 解析）
                List<FundLine> fundLinesAsOf = fundLinesUpTo(parsedFunds, d, 90);

                var sf = computeWithData(stock, d, stats, closeArr, highArr, lowArr, volSlice,
                    daySlice, rawClose, fundLinesAsOf, consensus, margin, valuation);
                if (sf.available() >= 3) {
                    results.put(d, sf);
                }
            } catch (Exception e) {
                LOG.debug("computeBatch {}@{}: {}", code, d, e.getMessage());
            }
        }
        return results;
    }

    /**
     * 检查 K 线根数是否足够计算所有策略因子，不足时写日志说明哪些因子缺失。
     * 每只股票在批处理开始时只打一次。
     */
    private static void checkInsufficientBars(String code, int maxBars) {
        if (maxBars >= MAX_REQUIRED_BARS) return;
        var missing = new ArrayList<String>();
        if (maxBars < 250) missing.add("ROADMAP/HORIZON_DIST/WAVE_POSITION(需250)");
        if (maxBars < 120) missing.add("MOMENTUM/PRICE52W/REVERSAL/ACCEL/CONSOL_ZONE/EFFECTIVE_VOLUME(需120)");
        if (maxBars < 60)  missing.add("ACCUMULATION/PATTERN_123/VOLUME_STRUCTURE/ANOMALY(需60)");
        if (maxBars < 20)  missing.add("VOLUME/LEADERSHIP/COUNTER_STRIKE/BEAR_STRIKE/VOL_PRICE_DIR/VOL_UNIFORM/BIDIR_DIVERGE/SELLER_OVERHANG/MOMENTUM_CLIMAX(需20)");
        if (!missing.isEmpty()) {
            LOG.warn("{}: 仅{}根K线，以下策略因子无法计算: {}", code, maxBars, String.join(", ", missing));
        }
    }

    /**
     * 纯因子计算（数据已加载好，只做数学运算）。
     * 与 {@link #compute} 的计算逻辑完全一致，区别是不再查 IO。
     *
     * <p>只计算策略因子（动量/估值/质量/成长/情绪/资金流等）。
     * 技术指标（MACD/RSI/KDJ/Bollinger）由 {@link TechPrecomputeService} 独立计算。
     */
    /**
     * 纯因子计算（数据已加载好，只做数学运算）。
     * 与 {@link #compute} 的计算逻辑完全一致，区别是不再查 IO。
     *
     * <p>只计算策略因子（动量/估值/质量/成长/情绪/资金流等）。
     * 技术指标（MACD/RSI/KDJ/Bollinger）由 {@link TechPrecomputeService} 独立计算。
     *
     * @param s            截至 asOf 的窗口统计（一次扫描共享，K 线为空时为 null）
     * @param close/high/low/vol 全量 K 线数组（与 s.n 配合取序列，供形态检测因子使用）
     * @param newsAsOf     预加载新闻截断到 asOf 的内容列表，null 时回退 newsCache 实时查询
     * @param fundFlowAsOf 预加载资金流截断到 asOf 的内容列表，null 时回退 fundFlowCache 实时查询
     * @param consensus    预加载的一致预期快照（逐日采集），null 时回退 consensusCache 实时查询
     * @param margin       预加载的融资融券明细（逐日采集），null 时回退 marginCache 实时查询
     */
    private StockFactors computeWithData(StockIdentity stock, LocalDate asOf,
                                         WindowStats s, double[] close, double[] high,
                                         double[] low, double[] vol, long[] days, double rawClose,
                                         List<FundLine> fundLines,
                                         List<ConsensusCache.Snapshot> consensus,
                                         List<MarginCache.MarginRecord> margin,
                                         List<ValuationCache.ValuationRecord> valuation) {
        Map<Factor, Double> f = new EnumMap<>(Factor.class);
        String code = stock.code();

        if (s != null && s.close > 0) {
            // 估值用真实价：s.close 是前复权价（含 asOf 之后分红的未来信息，
            // 历史 asOf 点的 adj 价会被事后改写）；动量/形态类继续用前复权。
            // raw 缺失时回退 adj（行为不变）。
            double price = rawClose > 0 ? rawClose : s.close;
            if (s.n >= 120) {
                f.put(Factor.MOMENTUM, momentumIntensity(s));
                f.put(Factor.REL_MOMENTUM, relMomentumIntensity(s, asOf));
                f.put(Factor.PRICE52W, price52wIntensity(s));
            }
            if (s.n >= 20) {
                f.put(Factor.VOLUME, volumeIntensity(s));
            }
            if (s.n >= 120) {
                f.put(Factor.REVERSAL, reversalIntensity(momentumRaw(s)));
            }
            if (s.n >= 60) {
                f.put(Factor.ACCUMULATION, accumulationIntensity(s));
            }
            if (s.n >= 250) {
                f.put(Factor.ROADMAP, roadmapStage(s));
                f.put(Factor.HORIZON_DIST, horizonDistance(s));
                f.put(Factor.WAVE_POSITION, wavePosition(s, bullRelax(asOf)));
            }
            if (s.n >= 120) {
                f.put(Factor.EFFECTIVE_VOLUME, effectiveVolume(s, close));
                f.put(Factor.CONSOL_ZONE, consolidationZone(s, close));
            }
            if (s.n >= 120) {
                // 艾古形态三件套（2026-10-20 量化方案）：基座 → 阴出 → 阳现。
                // 供 aigu-base 等"形态还原"门控使用；现行 aigu 门控不读这三个因子。
                var pm = com.jujin.agent.quant.AiguPatternMetrics.structure(close, high, low, vol, s.n);
                f.put(Factor.AIGU_BASE, com.jujin.agent.quant.AiguPatternMetrics.baseScore(pm.base()));
                f.put(Factor.AIGU_BEAR, com.jujin.agent.quant.AiguPatternMetrics.bearScore(pm.bear()));
                f.put(Factor.AIGU_STRIKE, com.jujin.agent.quant.AiguPatternMetrics.strikeScore(pm.strike()));
                // 缩量回调腿（逆击分的回调部分单独量化）— 供"强势回调续涨"门控作必要条件
                var pmPull = com.jujin.agent.quant.AiguPatternMetrics.pullback(close, vol, s.n);
                f.put(Factor.AIGU_PULLBACK, com.jujin.agent.quant.AiguPatternMetrics.pullbackScore(pmPull));
            }
            if (s.n >= 60) {
                f.put(Factor.VOLUME_STRUCTURE, volumeStructure(s, vol));
            }
            if (s.n >= 60) {
                f.put(Factor.PATTERN_123, pattern123Intensity(close, vol, s.n));
                f.put(Factor.ANOMALY, anomalyIntensity(s, close, low, days,
                    benchmarkDailyReturns(asOf)));
            }
            if (s.n >= 20) {
                f.put(Factor.COUNTER_STRIKE, counterStrikeIntensity(close, high, vol, s.n));
                f.put(Factor.BEAR_STRIKE, bearStrikeIntensity(s, close, high, vol));
                f.put(Factor.VOL_PRICE_DIR, volPriceDirection(s));
                f.put(Factor.VOL_UNIFORM, volumeUniformity(s));
                f.put(Factor.BIDIR_DIVERGE, bidirDivergence(close, vol, s.n));
                f.put(Factor.SELLER_OVERHANG, sellerOverhang(s, close, high, vol));
                f.put(Factor.MOMENTUM_CLIMAX, momentumClimax(close, vol, s.n));
            }
            boolean latestLossMaking = latestHasLoss(fundLines);
            Double ttmEps = ttmEpsFromFundLines(fundLines);
            if (!latestLossMaking && ttmEps != null && ttmEps > 0) {
                double ttmPe = price / ttmEps;
                f.put(Factor.PE, peIntensity(ttmPe));
                // 合成 PEG = TTM PE / 最新季净利增速（GARP 核心，全历史可用、无前视）
                // 仅 G>0 时计算：负增长已由 EPS_GROWTH(0.20) 强惩罚，PEG 专注
                // 衡量"成长股的估值合理性"，避免变成二元信号（实测 G≤0→100 占 60%）
                Double growthPct = fundLines != null && !fundLines.isEmpty()
                    && fundLines.get(fundLines.size() - 1).fund() != null
                    ? fundLines.get(fundLines.size() - 1).fund().netProfitYoy()
                    : null;
                if (growthPct != null && growthPct > 0) {
                    double peg = ttmPe / growthPct;
                    f.put(Factor.PEG, clamp(peg / 3.0 * 100));
                }
            }
            computeFundamentals(fundLines, price, f);

            // 一致预期因子（数据层已预加载；内部按 asOf 截断，无前视）
            computeConsensus(consensus, margin, price, asOf, f);

            // 估值历史分位（东财日频 PE 序列，仅用 ≤ asOf 的窗口）
            computeValuationPercentile(valuation, price, f);
        }

        // 交互因子
        if (f.containsKey(Factor.CASH_QUALITY) && f.containsKey(Factor.ROE)) {
            f.put(Factor.TRUE_PROFIT, Math.min(f.get(Factor.CASH_QUALITY), f.get(Factor.ROE)));
        }
        if (s != null && s.n >= 120) {
            double m20 = momentumRaw20(s);
            double m60 = momentumRaw60(s);
            // 带宽 ±0.3（原 ±0.2，强势日 43% 饱和在 100）
            f.put(Factor.MOMENTUM_ACCEL, clamp((m20 - m60 + 0.3) / 0.6 * 100));
        }
        return StockFactors.of(f);
    }

    /**
     * 截取 K 线到某个日期（含）。
     *
     * <p>{@link #computeBatch} 一次性加载了跨 400+ 天的全量 K 线数组，
     * 计算某一天时需要截取当天的前视数据，避免引入未来信息。
     * 二分查找 O(log n)，返回截至 upTo 的 bar 数量（含）。
     */
    private static int filterBarsUpToIndex(List<KLineBar> all, LocalDate upTo) {
        // allBars 按日期升序（KlineStore 保证）；二分定位第一个 date > upTo 的位置
        int lo = 0, hi = all.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (!all.get(mid).date().isAfter(upTo)) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    // ═══════════════════════════════════════════════════
    // WindowStats — 一次扫描产出全部 K 线窗口中间量
    // ═══════════════════════════════════════════════════

    /**
     * 截至某日的 K 线窗口统计 —— 一次倒序扫描 [n-250, n) 产出全部窗口中间量，
     * 供各 K 线因子共享。替代旧的逐因子重复窗口扫描（约 80 次 → 1 次/天/股）。
     *
     * <p>所有字段与原逐因子实现逐一对齐（公式不变，仅合并数据来源）：
     * <ul>
     *   <li>close* = 窗口起点收盘（动量/趋势用）</li>
     *   <li>hi* / lo* = 窗口内 high/low 极值；hiClose250/loClose250 = 250 日 close 极值</li>
     *   <li>vol* = 窗口内成交量总和；volSq20 = 20 日量平方和（CV 用）</li>
     *   <li>vwap60 = 60 日量加权均价；volAbove120 = 120 日内 high&gt;close 的量总和</li>
     *   <li>ema250 = 250 日 EMA（正序递推）；upDays5 = 近 5 日收涨天数</li>
     * </ul>
     */
    static final class WindowStats {
        final int n;
        final double close, closePrev, close5, close10, close20, close60, close120;
        final double hi5, lo5, hi20, lo20, hi60, lo60, hi250, lo250;
        final double hiClose250, loClose250;
        final double volToday, vol3, vol5, vol20, vol60, vol120, volSq20;
        final double vwap60, volAbove120;
        final double ema250;
        final int upDays5;

        private WindowStats(int n, double close, double closePrev, double close5, double close10,
                            double close20, double close60, double close120,
                            double hi5, double lo5, double hi20, double lo20, double hi60, double lo60,
                            double hi250, double lo250, double hiClose250, double loClose250,
                            double volToday, double vol3, double vol5, double vol20, double vol60,
                            double vol120, double volSq20, double vwap60, double volAbove120,
                            double ema250, int upDays5) {
            this.n = n;
            this.close = close; this.closePrev = closePrev;
            this.close5 = close5; this.close10 = close10;
            this.close20 = close20; this.close60 = close60; this.close120 = close120;
            this.hi5 = hi5; this.lo5 = lo5; this.hi20 = hi20; this.lo20 = lo20;
            this.hi60 = hi60; this.lo60 = lo60; this.hi250 = hi250; this.lo250 = lo250;
            this.hiClose250 = hiClose250; this.loClose250 = loClose250;
            this.volToday = volToday; this.vol3 = vol3; this.vol5 = vol5;
            this.vol20 = vol20; this.vol60 = vol60; this.vol120 = vol120; this.volSq20 = volSq20;
            this.vwap60 = vwap60; this.volAbove120 = volAbove120;
            this.ema250 = ema250; this.upDays5 = upDays5;
        }

        /**
         * 一次扫描产出截至 n 的窗口统计（n = 有效 bar 数，调用方保证 n &gt; 0）。
         * 主循环倒序 250 根累加全部窗口中间量 + 正序递推 EMA250。
         */
        static WindowStats scan(double[] close, double[] high, double[] low, double[] vol, int n) {
            int w = Math.min(250, n);
            double closeNow = close[n - 1];
            double closePrev = n >= 2 ? close[n - 2] : Double.NaN;

            double hi5 = -Double.MAX_VALUE, lo5 = Double.MAX_VALUE;
            double hi20 = -Double.MAX_VALUE, lo20 = Double.MAX_VALUE;
            double hi60 = -Double.MAX_VALUE, lo60 = Double.MAX_VALUE;
            double hi250 = -Double.MAX_VALUE, lo250 = Double.MAX_VALUE;
            double hiClose250 = -Double.MAX_VALUE, loClose250 = Double.MAX_VALUE;
            double volToday = vol[n - 1], vol3 = 0, vol5 = 0, vol20 = 0, vol60 = 0, vol120 = 0;
            double volSq20 = 0, vwapNum = 0, vwapDen = 0, volAbove = 0;
            double close5 = Double.NaN, close10 = Double.NaN, close20 = Double.NaN;
            double close60 = Double.NaN, close120 = Double.NaN;
            int upDays5 = 0;

            for (int k = 1; k <= w; k++) {
                int i = n - k;
                double c = close[i], h = high[i], l = low[i], v = vol[i];
                if (k == 5) close5 = c;
                if (k == 10) close10 = c;
                if (k == 20) close20 = c;
                if (k == 60) close60 = c;
                if (k == 120) close120 = c;
                if (k <= 5) {
                    if (h > hi5) hi5 = h;
                    if (l < lo5) lo5 = l;
                    vol5 += v;
                    if (i > 0 && c > close[i - 1]) upDays5++;
                }
                if (k <= 3) vol3 += v;
                if (k <= 20) {
                    if (h > hi20) hi20 = h;
                    if (l < lo20) lo20 = l;
                    vol20 += v;
                    volSq20 += v * v;
                }
                if (k <= 60) {
                    if (h > hi60) hi60 = h;
                    if (l < lo60) lo60 = l;
                    vol60 += v;
                    vwapNum += ((h + l + c) / 3) * v;
                    vwapDen += v;
                }
                if (k <= 120) {
                    vol120 += v;
                    if (h > closeNow) volAbove += v;
                }
                if (k <= 250) {
                    if (h > hi250) hi250 = h;
                    if (l < lo250) lo250 = l;
                    if (c > 0) {
                        if (c > hiClose250) hiClose250 = c;
                        if (c < loClose250) loClose250 = c;
                    }
                }
            }
            // 与 horizonDistance 原实现对齐：emaPeriod = min(250, n)
            int emaPeriod = Math.min(250, n);
            double alpha = 2.0 / (emaPeriod + 1);
            double ema = close[n - emaPeriod];
            for (int i = n - emaPeriod + 1; i < n; i++) ema += alpha * (close[i] - ema);

            return new WindowStats(n, closeNow, closePrev, close5, close10, close20, close60, close120,
                hi5, lo5, hi20, lo20, hi60, lo60, hi250, lo250, hiClose250, loClose250,
                volToday, vol3, vol5, vol20, vol60, vol120, volSq20,
                vwapDen > 0 ? vwapNum / vwapDen : closeNow, volAbove, ema, upDays5);
        }
    }

    /**
     * 预解析基本面行为 FundLine 列表（按 reportDate 升序，同日期最后一条胜出）。
     *
     * <p>每股票仅一次 JSON 解析，逐日 {@link #fundLinesUpTo} 二分截断复用，
     * 替代旧的逐日重新 parseFund 全部季报（computeFundamentals/computeStability/
     * computeGrowth/latestHasLoss/ttmEps 每天各解析一遍）。
     */
    private static List<FundLine> parseFundLines(List<String> lines) {
        if (lines == null || lines.isEmpty()) return List.of();
        // 与旧 dedupAndSort 语义一致：按 reportDate 去重（同日期最后一条胜出），按日期升序
        var map = new LinkedHashMap<LocalDate, FundLine>();
        for (String line : lines) {
            try {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                String ds = o.getString("reportDate");
                if (ds == null) continue;
                String ad = o.getString("announceDate");   // 真实公告日(东财 NOTICE_DATE), null=估算回退
                map.put(LocalDate.parse(ds.substring(0, 10)),
                    new FundLine(LocalDate.parse(ds.substring(0, 10)),
                        ad != null ? LocalDate.parse(ad.substring(0, 10)) : null,
                        parseFund(line), line));
            } catch (Exception ignored) {}
        }
        return map.values().stream()
            .sorted(java.util.Comparator.comparing(FundLine::reportDate))
            .collect(Collectors.toList());
    }

    /**
     * 过滤基本面数据：仅保留在 asOf 前已发布（考虑 publishLag）的季报。
     *
     * <p>A 股财报有 90 天发布延迟（年报 4 月底前，季报 1 个月），
     * 直接在 asOf 日期使用最新报表会引入前视偏差。
     * 此方法通过 {@code reportDate + publishLagDays <= asOf} 二分截断（O(log n)）。
     */
    private static List<FundLine> fundLinesUpTo(
            List<FundLine> sorted, LocalDate asOf, int publishLagDays) {
        if (sorted == null || sorted.isEmpty()) return List.of();
        int lo = 0, hi = sorted.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            // 财报可用性: 真实披露日(announceDate)优先, null 回退监管截止日估算
            // (Q1→4-30, H1→8-31, Q3→10-31, 年报→次年4-30; 均不早于真实披露→无前视)。
            // 2026-08 诊断: 固定+90天使增速反转信号迟到3个月(药明2025Q1于6月底才可用,
            // 股价已提前反映反转), 披露日模型让其 5 月中可用; 2026-08-18 起用东财
            // NOTICE_DATE 真实公告日(药明年报3-18 vs 估算4-30, 提前43天)。
            var line = sorted.get(mid);
            LocalDate avail = line.announceDate() != null
                ? line.announceDate() : disclosureDate(line.reportDate(), publishLagDays);
            if (!avail.isAfter(asOf)) lo = mid + 1;
            else hi = mid;
        }
        return lo > 0 ? sorted.subList(0, lo) : List.of();
    }

    /** 财报披露日 = 报告期 + 按报告类型确定的披露延迟（真实披露规则近似）。 */
    private static LocalDate disclosureDate(LocalDate reportDate, int fallbackLag) {
        int m = reportDate.getMonthValue(), d = reportDate.getDayOfMonth();
        int lag;
        if (m == 3 && d == 31) lag = 30;        // 一季报 → 4-30
        else if (m == 6 && d == 30) lag = 62;   // 半年报 → 8-31
        else if (m == 9 && d == 30) lag = 31;   // 三季报 → 10-31
        else if (m == 12 && d == 31) lag = 120; // 年报 → 次年 4-30
        else lag = fallbackLag;
        return reportDate.plusDays(lag);
    }

    /**
     * A 股财报损益类科目（ROE/营收/净利/EPS）为累计口径：Q1(3月)≈全年 1/4、H1(6月)≈1/2、Q3(9月)≈3/4。
     * 披露日模型下最新报告期可能是 Q1，直接用累计值与年报口径比较会系统性偏低
     * （ROE/规模分降、PS 虚高 4 倍、股息率虚低 4 倍），
     * 因此按报告期月数年化（Q1×4、H1×2、Q3×4/3、年报×1），使各期可比。
     */
    static double annualizeCumulative(LocalDate reportDate, double v) {
        int m = reportDate.getMonthValue();
        double factor = switch (m) {
            case 3 -> 4.0;
            case 6 -> 2.0;
            case 9 -> 4.0 / 3;
            default -> 1.0;
        };
        return v * factor;
    }

    /** ROE 年化（见 {@link #annualizeCumulative}）。 */
    static double annualizeRoe(LocalDate reportDate, double roe) {
        return annualizeCumulative(reportDate, roe);
    }

    // ═══════════════════════════════════════════════════
    // 基本面: PB/ROE/毛利/净利/负债/流动 + PS + 股息 + 成长 + 稳定性
    // ═══════════════════════════════════════════════════

    private void computeFundamentals(List<FundLine> lines, double price,
                                      Map<Factor, Double> f) {
        if (lines == null || lines.isEmpty()) return;

        // 最新一期基本面快照（已预解析，不再重复 parseFund）
        FundLine latestLine = lines.get(lines.size() - 1);
        Fund latest = latestLine.fund();
        // 负净资产闸门: 资不抵债则所有盈利/估值因子归零
        boolean insolvent = latest != null
            && latest.totalEquity != null && latest.totalEquity <= 0;
        if (latest != null) {

            if (latest.bps != null && latest.bps > 0) {
                f.put(Factor.PB, insolvent ? 0 : pbIntensity(price / latest.bps));
            }
            f.put(Factor.ROE, insolvent ? 0 : (latest.roe != null
                    ? pctIntensity(annualizeRoe(latestLine.reportDate(), latest.roe), 40) : null));
            if (latest.grossMargin != null) f.put(Factor.GROSS_MARGIN, insolvent ? 0 : pctIntensity(latest.grossMargin, 60));
            if (latest.netMargin != null) f.put(Factor.NET_MARGIN, insolvent ? 0 : pctIntensity(latest.netMargin, 40));
            if (latest.debtRatio != null) f.put(Factor.DEBT, insolvent ? 0 : pctIntensity(latest.debtRatio, 100));
            if (latest.currentRatio != null) f.put(Factor.CURRENT_RATIO, insolvent ? 0 : pctIntensity(latest.currentRatio, 3));

            // PS 市销率: shares=netProfit/EPS → PS=price/(revenue/shares)
            // 注意: revenue 为累计口径, 需年化后再算 (Q1 下不年化 PS 会虚高 4 倍)
            if (!insolvent
                    && latest.revenue != null && latest.revenue > 0
                    && latest.netProfit != null && latest.netProfit > 0
                    && latest.eps != null && latest.eps > 0) {
                double shares = latest.netProfit / latest.eps;
                double revenuePerShare = annualizeCumulative(latestLine.reportDate(), latest.revenue) / shares;
                if (revenuePerShare > 0) {
                    double ps = price / revenuePerShare;
                    f.put(Factor.PS, psIntensity(ps));
                }
            }

            // 股息率: 年报 EPS × 30% 估算每股股息（A股平均分红率）
            // 仅对企业有持续盈利的股票生效; EPS≤0 的不参与
            // 注意: EPS 为累计口径, 需年化 (Q1 下不年化股息率会虚低 4 倍)
            if (latest.eps != null && latest.eps > 0
                    && latest.netProfit != null && latest.netProfit > 0
                    && price > 0) {
                double estDividend = annualizeCumulative(latestLine.reportDate(), latest.eps) * 0.30;
                double yield = estDividend / price * 100;
                f.put(Factor.DIVIDEND, pctIntensity(yield, 5)); // 5%=满分
            }
        }

        // 成长: 匹配同季 (mm-dd) 做 YoY
        if (insolvent) zeroOut(f, Factor.EPS_GROWTH, Factor.REV_GROWTH, Factor.STABILITY,
            Factor.REVENUE_SCALE,
            Factor.TRUE_PROFIT, Factor.CASH_QUALITY,
            Factor.ACCUMULATION, Factor.ROADMAP);
        else {
            computeGrowth(lines, f);
            computeStability(lines, f);

            // 规模因子 + 深度质量因子（12字段补全后新增）
            // 注意: revenue 为累计口径, 年化后再做规模/周转 (Q1 下不年化规模分会被砍到 1/4)
            if (latest != null) {
                Double annualRevenue = latest.revenue != null && latest.revenue > 0
                        ? annualizeCumulative(latestLine.reportDate(), latest.revenue) : null;
                if (annualRevenue != null) {
                    f.put(Factor.REVENUE_SCALE, scaleIntensity(annualRevenue));
                }
                // 深度质量: 从 JSON 提取 balance sheet + cash flow 字段（仅最新一期，每日一次解析可接受）
                String latestJson = latestLine.rawJson();
                computeDeepQuality(latestJson, annualRevenue, latest.netProfit, latest.eps, f);
            }
        }
    }

    private static void zeroOut(Map<Factor, Double> f, Factor... factors) {
        for (var x : factors) f.put(x, 0.0);
    }

    /** 现金质量 / 资产周转率 / 权益乘数 / ROA（依赖 balance sheet + cash flow）。 */
    private void computeDeepQuality(String json, Double revenue, Double netProfit,
                                     Double eps, Map<Factor, Double> f) {
        try {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
            // 总资产 / 归母权益（优先 API 直接值，无则用 bps 推导）
            Double ta = dbl(o, "totalAssets");
            Double te = dbl(o, "totalEquity");
            // 每股经营现金流
            Double ocfs = dbl(o, "opCashFlowPerShare");

            // Asset turnover = revenue / totalAssets
            if (ta != null && ta > 0 && revenue != null && revenue > 0) {
                double turnover = revenue / ta;
                f.put(Factor.ASSET_TURNOVER, clamp(turnover / 3.0 * 100));
            }
            // Cash quality = opCashFlowPerShare / eps
            if (ocfs != null && eps != null && eps > 0) {
                double cq = ocfs / eps;
                // 带宽 [0,2]（原 cq×100 无上限，实测 60-80% 双峰饱和在 0/100）
                f.put(Factor.CASH_QUALITY, clamp(cq / 2.0 * 100));
            }
        } catch (Exception ignored) {}
    }

    /** 从预解析基本面行算 TTM EPS（复用 ValuationScoreUtil 数值算法，零 JSON 解析）。 */
    private static Double ttmEpsFromFundLines(List<FundLine> lines) {
        if (lines == null || lines.isEmpty()) return null;
        var epsMap = new LinkedHashMap<LocalDate, Double>();
        for (var l : lines) {
            if (l.fund() != null && l.fund().eps() != null && l.fund().eps() > 0)
                epsMap.put(l.reportDate(), l.fund().eps());
        }
        return ValuationScoreUtil.ttmEpsFromEpsRows(epsMap);
    }

    // ═══════════════════════════════════════════════════
    // 去重/排序/解析
    // ═══════════════════════════════════════════════════

    private void computeGrowth(List<FundLine> sorted,
                                Map<Factor, Double> f) {
        if (sorted.size() < 2) return;

        var latest = sorted.get(sorted.size() - 1);
        String mmdd = latest.reportDate().toString().substring(5, 10);
        String year = latest.reportDate().toString().substring(0, 4);
        Fund latestFund = latest.fund();
        if (latestFund == null) return;

        for (int i = sorted.size() - 2; i >= 0; i--) {
            var cand = sorted.get(i);
            String cMmdd = cand.reportDate().toString().substring(5, 10);
            String cYear = cand.reportDate().toString().substring(0, 4);
            if (cMmdd.equals(mmdd) && !cYear.equals(year)) {
                Fund yearAgo = cand.fund();
                if (yearAgo == null) break;
                if (latestFund.eps != null && yearAgo.eps != null && yearAgo.eps > 0) {
                    double growth = (latestFund.eps - yearAgo.eps) / yearAgo.eps;
                    f.put(Factor.EPS_GROWTH, pctIntensity(growth * 100, 50));
                    // 增速加速度(环比改善): 最新期YoY − 上期(去年)YoY — 捕获增速反转
                    // (药明康德 2024Q1 -11% → 2025Q1 +89%: 静态增速低分但改善+100pp → 高分)
                    for (int j = i - 1; j >= 0; j--) {
                        var cand2 = sorted.get(j);
                        if (cand2.reportDate().toString().substring(5, 10).equals(cMmdd)
                            && !cand2.reportDate().toString().substring(0, 4).equals(cYear)) {
                            Fund twoYearsAgo = cand2.fund();
                            if (twoYearsAgo != null && twoYearsAgo.eps != null && twoYearsAgo.eps > 0) {
                                double prevGrowth = (yearAgo.eps - twoYearsAgo.eps) / twoYearsAgo.eps;
                                double accelPp = (growth - prevGrowth) * 100;  // 百分点
                                f.put(Factor.GROWTH_ACCEL, pctIntensity(accelPp, 100));
                            }
                            break;
                        }
                    }
                } else {
                    // 回退: 同源 netProfitYoy（原 SECTOR_EARNINGS 数据源，已预解析到 Fund），
                    // 保证 SECTOR_EARNINGS→EPS_GROWTH 合并后覆盖率一致（~98%）
                    if (latestFund.netProfitYoy != null) {
                        f.put(Factor.EPS_GROWTH, pctIntensity(Math.max(latestFund.netProfitYoy, 0), 50));
                    }
                }
                if (latestFund.revenue != null && yearAgo.revenue != null && yearAgo.revenue > 0) {
                    double growth = (latestFund.revenue - yearAgo.revenue) / yearAgo.revenue;
                    f.put(Factor.REV_GROWTH, pctIntensity(growth * 100, 50));
                }
                break;
            }
        }
    }

    // ═══════════════════════════════════════════════════
    // 一致预期 × 融资融券（数据层已预加载，此处纯内存运算）
    // ═══════════════════════════════════════════════════

    /**
     * 一致预期 / 两融因子 — 数据由 {@link #computeBatch} 预加载传入。
     *
     * <ul>
     *   <li>{@link Factor#EXPECT_PEG} — 预期PEG = 次年预期PE / 一致预期EPS增速(%)：
     *       与 {@link Factor#PEG} 同口径（越高=越贵，强度=peg/3×100 截断）。仅增速&gt;0 计算。</li>
     *   <li>{@link Factor#EXPECT_REVISION} — 预期修正 = 同财年EPS预测 vs 20日前 的变化率：
     *       上修=乐观（高分）。</li>
     *   <li>{@link Factor#MARGIN_NET_BUY} — 融资净买入(5日累计, 亿)：杠杆资金流入方向。</li>
     *   <li>{@link Factor#MARGIN_BAL_RATIO} — 融资余额/流通市值(%)：杠杆拥挤度（越高越拥挤）。</li>
     * </ul>
     */
    private void computeConsensus(List<ConsensusCache.Snapshot> consensus,
                                  List<MarginCache.MarginRecord> margin,
                                  double price, LocalDate asOf, Map<Factor, Double> f) {
        if (consensus == null || consensus.isEmpty() || price <= 0) return;

        // 最新采集日（≤ asOf；回测逐日调用时列表含未来快照，必须按日过滤，否则前视）
        ConsensusCache.Snapshot latest = null;
        for (var s : consensus) {
            if (!s.date().isAfter(asOf)) latest = s;
        }
        if (latest == null) return;

        // ① EXPECT_PEG：最近两个财年的预期 EPS 增速 + 次年预期 PE
        //    取财年最小的两年（最近可得），EPS 升序（querySnapshots 已按财年升序）
        var eps = latest.records().stream()
            .filter(r -> r.eps() != null && r.eps() > 0)
            .sorted(java.util.Comparator.comparing(ConsensusCache.ConsensusRecord::fiscalYear))
            .toList();
        if (eps.size() >= 2) {
            double g = (eps.get(1).eps() - eps.get(0).eps()) / eps.get(0).eps() * 100;  // 明年 vs 今年
            if (g > 0) {
                double fwdPe = price / eps.get(1).eps();
                double peg = fwdPe / g;
                // 与 Factor.PEG 同口径（越高=越贵），符号由策略权重决定
                f.put(Factor.EXPECT_PEG, clamp(peg / 3.0 * 100));
            }
        }

        // ② EXPECT_REVISION：同财年 EPS 预测 vs ~20 日前的变化率（财年对齐，避免跨年比较）
        LocalDate refDate = latest.date().minusDays(20);
        ConsensusCache.Snapshot pastSnap = null;
        for (var s : consensus) {
            if (!s.date().isAfter(refDate)) pastSnap = s;
        }
        if (pastSnap != null && !eps.isEmpty()) {
            var pastByFy = new java.util.HashMap<String, Double>();
            for (var r : pastSnap.records()) {
                if (r.eps() != null && r.eps() > 0) pastByFy.put(r.fiscalYear(), r.eps());
            }
            for (var nowRec : eps) {
                Double pastEps = pastByFy.get(nowRec.fiscalYear());
                if (pastEps != null && pastEps > 0) {
                    double rev = (nowRec.eps() - pastEps) / pastEps * 100;   // %
                    f.put(Factor.EXPECT_REVISION, clamp((rev + 5) / 10 * 100));  // ±5% → 0/100
                    break;
                }
            }
        }

        // ③④ 两融（取 ≤ asOf 的最新一条）
        if (margin != null && !margin.isEmpty()) {
            var latestM = margin.stream()
                .filter(m -> !m.date().isAfter(asOf))
                .reduce((a, b) -> b)
                .orElse(null);
            if (latestM != null) {
                if (latestM.financeNetBuy5D() != null) {
                    f.put(Factor.MARGIN_NET_BUY,
                        clamp((latestM.financeNetBuy5D().doubleValue() + 5) / 10 * 100));  // ±5亿 → 0/100
                }
                if (latestM.ratioPct() != null) {
                    f.put(Factor.MARGIN_BAL_RATIO,
                        clamp(latestM.ratioPct().doubleValue() / 5 * 100));  // 0-5% → 0-100
                }
            }
        }
    }

    /**
     * 估值历史分位 — 当前 PE-TTM 在该股自身历史窗口内的百分位（0-100，越高越贵）。
     *
     * <p>数据来自 {@code market/valuation/{code}.jsonl}（东财日频 PE/PB 序列，
     * 首次深度≈2 年，之后逐日增量）。与同期 PE 因子相比，本因子消除行业/风格差异，
     * 回答"相对自己贵不贵"。
     *
     * <p>样本门槛 120 根（约半年）：样本不足时<strong>不输出</strong>该因子，
     * 避免短窗口分位抖动（新上市股自然缺失）。
     */
    private void computeValuationPercentile(List<ValuationCache.ValuationRecord> valuation,
                                            double price, Map<Factor, Double> f) {
        if (valuation == null || valuation.size() < 120) return;
        var pes = new ArrayList<Double>(valuation.size());
        for (var r : valuation) {
            if (r.peTtm() != null) {
                double v = r.peTtm().doubleValue();
                if (v > 0) pes.add(v);   // 亏损股 PE 为负/空，剔除
            }
        }
        if (pes.size() < 120) return;
        double cur = pes.get(pes.size() - 1);   // 序列按日期升序，末位=最新（≤ asOf）
        int below = 0;
        for (double v : pes) if (v <= cur) below++;
        f.put(Factor.PE_PCTL, clamp((double) below / pes.size() * 100));
    }

    private void computeStability(List<FundLine> sorted,
                                   Map<Factor, Double> f) {
        var roes = new ArrayList<Double>();
        for (var e : sorted) {
            Fund fu = e.fund();
            if (fu != null && fu.roe != null) roes.add(annualizeRoe(e.reportDate(), fu.roe));
        }
        if (roes.size() >= 3) {
            double mean = roes.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            double var = roes.stream().mapToDouble(r -> (r - mean) * (r - mean)).average().orElse(0);
            double std = Math.sqrt(var);
            f.put(Factor.STABILITY, clamp((20 - std) / 20 * 100));
        }
    }

    // ═══════════════════════════════════════════════════
    // 强度归一化 (0-100, 越高=因子越显著)
    // ═══════════════════════════════════════════════════

    /** 最新一期是否资不抵债: totalEquity≤0 → PE 无意义，跳过。 */
    private static boolean latestHasLoss(List<FundLine> lines) {
        if (lines == null || lines.isEmpty()) return false;
        Fund f = lines.get(lines.size() - 1).fund();
        return f != null && f.totalEquity != null && f.totalEquity <= 0;
    }

    /** PE 强度: [5,40] → 0-100。5 以下极便宜(0),40 以上极贵(100)。 */
    private static double peIntensity(double pe) {
        // 带宽 [5,80]（原 [5,40] 实测 40-55% 饱和在 100，A 股 PE 分布右尾更厚）
        return clamp((pe - 5) / (80 - 5) * 100);
    }

    /** PB 强度: [0.5,5] → 0-100。0.5 以下破净(0),5 以上极贵(100)。 */
    private static double pbIntensity(double pb) {
        return clamp((pb - 0.5) / (5 - 0.5) * 100);
    }

    /** PS 强度: [0.3,5] → 0-100。0.3 以下极便宜,5 以上极贵。 */
    private static double psIntensity(double ps) {
        // 带宽 [0.3,15]（原 [0.3,5] 实测 20-79% 饱和在 100，小盘股 PS 偏高）
        return clamp((ps - 0.3) / (15 - 0.3) * 100);
    }

    /**
     * 百分比强度归一化。full 为该指标的经验上限,full 以上=100。
     * <pre>
     *   ROE full=40        A股 ROE 实际分布多在 [0,25], 40 为高ROE上限
     *   毛利率 full=60      毛利率分布宽, 60%+ 属高毛利消费/医药
     *   净利率 full=40      40%+ 属极优质
     *   负债率 full=100     100% 杠杆上限
     *   流动比 full=3       3倍流动比已很安全
     *   增速 full=50        50% YoY增速上限(超出即满分)
     *   股息率 full=5       5%=满分(年化5%已很高)
     * </pre>
     */
    private static double pctIntensity(Double pct, double full) {
        if (pct == null) return Factor.NEUTRAL;
        return clamp(pct / full * 100);
    }

    /** 动量强度: 约半年(120根日K)收益, [-30%,+50%] → 0-100。调用前已确认 n≥120。 */
    private static double momentumIntensity(WindowStats s) {
        double ret = momentumRaw(s);
        return clamp((ret + 0.3) / (0.5 + 0.3) * 100);
    }

    /** 相对强度基准 — 中证500（000905，全市场代表），index 子目录。 */
    private static final String REL_MOMENTUM_BENCHMARK = "000905";

    /** 市场 120 日动量缓存: asOf → 基准收益（批次内确定，预计算冻结生效时一次性计算）。 */
    private final java.util.concurrent.ConcurrentHashMap<LocalDate, Double> benchmarkMomentumCache =
        new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 相对强度因子: 个股120日收益 − 市场(000905)120日收益。
     * 消除"大盘普涨段的绝对动量虚高"与"市场转弱期的逆势追高" —
     * 动量策略在 Q4 市场转弱仍买入强势股的亏损场景下自动衰减。
     */
    private double relMomentumIntensity(WindowStats s, LocalDate asOf) {
        double ret = momentumRaw(s);
        double mktRet = benchmarkMomentum(asOf);
        double rel = ret - mktRet;
        return clamp((rel + 0.3) / (0.5 + 0.3) * 100);
    }

    /** 基准指数截至 asOf 的 120 日收益（缓存 per 交易日；失败不缓存，下次重算）。 */
    private double benchmarkMomentum(LocalDate asOf) {
        Double hit = benchmarkMomentumCache.get(asOf);
        if (hit != null) return hit;
        double v;
        try {
            var bars = klineStore.queryIndex(REL_MOMENTUM_BENCHMARK, Market.CN,
                KlineStore.Period.DAILY, asOf.minusDays(400), asOf);
            // 与个股腿 WindowStats.close120 同窗：close[n-1]/close[n-120]，
            // 旧实现取 121 档前的价，多算一天、系统性偏置相对动量。
            if (bars.size() < 120) return 0.0;
            double p0 = bars.get(bars.size() - 120).close().doubleValue();
            double p1 = bars.get(bars.size() - 1).close().doubleValue();
            v = p0 > 0 ? p1 / p0 - 1 : 0.0;
        } catch (Exception e) {
            return 0.0;
        }
        benchmarkMomentumCache.put(asOf, v);
        return v;
    }

    /** 基准指数日收益表（缓存 per 交易日，近 90 日）— ANOMALY 逆常性对齐用。 */
    private final java.util.concurrent.ConcurrentHashMap<LocalDate, Map<LocalDate, Double>>
        benchReturnCache = new java.util.concurrent.ConcurrentHashMap<>();

    private Map<LocalDate, Double> benchmarkDailyReturns(LocalDate asOf) {
        var hit = benchReturnCache.get(asOf);
        if (hit != null) return hit;
        Map<LocalDate, Double> m;
        try {
            var bars = klineStore.queryIndex(REL_MOMENTUM_BENCHMARK, Market.CN,
                KlineStore.Period.DAILY, asOf.minusDays(90), asOf);
            m = new java.util.HashMap<LocalDate, Double>(bars.size());
            for (int i = 1; i < bars.size(); i++) {
                double p0 = bars.get(i - 1).close().doubleValue();
                if (p0 > 0) m.put(bars.get(i).date(), bars.get(i).close().doubleValue() / p0 - 1);
            }
            m = Map.copyOf(m);
        } catch (Exception e) {
            return Map.of();
        }
        // 空表同样不缓存（指数缺数时 ANOMALY 应随补采恢复，而非永久归零）
        if (m.isEmpty()) return m;
        benchReturnCache.put(asOf, m);
        return m;
    }

    /**
     * 逆常性: "量价形态分成正量价形态和逆量价形态。正无庄，逆有庄。"
     *
     * <p>常识预期 → 反常信号（庄影承接痕迹）:
     * <ol>
     *   <li><b>该跌不跌</b>(0-50): 近60日基准大跌日(≤-1%)中，个股收平/收涨
     *       (≥-0.3%)的占比——大盘杀跌时有资金逆势兜住抛压；样本&lt;3 个大跌日
     *       不下判断（中性）</li>
     *   <li><b>破位收回</b>(0-30): 近20日盘中跌破前15日最低收盘但收盘收回——
     *       支撑被击穿的恐慌盘被尽数接走</li>
     *   <li><b>缩量抗跌</b>(0-20): 近10日下跌但量能萎缩至8成以下——抛压枯竭，
     *       跌不动</li>
     * </ol>
     * <p>需要 ≥60 根 K 线 + 基准指数日线（index 子目录）。
     */
    private static double anomalyIntensity(WindowStats s, double[] close, double[] low,
                                           long[] days, Map<LocalDate, Double> benchRet) {
        int n = s.n;
        int lookback = Math.min(60, n - 1);

        // A. 该跌不跌 (0-50)
        int bigDownDays = 0, resilient = 0;
        for (int i = n - lookback; i < n; i++) {
            Double br = benchRet.get(java.time.LocalDate.ofEpochDay(days[i]));
            if (br == null || br > -0.01) continue;
            bigDownDays++;
            double r = close[i - 1] > 0 ? close[i] / close[i - 1] - 1 : 0;
            if (r >= -0.003) resilient++;
        }
        if (bigDownDays < 3) return 20; // 大跌日样本不足——逆常性无从谈起, 给低分而非中性(2026-10 审计修正)
        double a = clamp((double) resilient / bigDownDays * 50);

        // B. 破位收回 (0-30): 盘中跌破前15日最低收盘、收盘站回 = 假破位
        int fakeBreaks = 0;
        int bStart = Math.max(16, n - 20);
        for (int i = bStart; i < n; i++) {
            double support = Double.MAX_VALUE;
            for (int j = i - 15; j <= i - 1; j++) support = Math.min(support, close[j]);
            if (low[i] < support && close[i] > support) fakeBreaks++;
        }
        double b = clamp(fakeBreaks / 2.0 * 30); // 2 次即满分

        // C. 缩量抗跌 (0-20)
        double ret10 = n >= 11 && close[n - 11] > 0 ? s.close / close[n - 11] - 1 : 0;
        double vr = s.vol20 > 0 ? (s.vol5 / 5.0) / (s.vol20 / 20.0) : 1;
        double c = (ret10 < -0.01 && vr < 0.85) ? 20
                 : (ret10 <= 0.01 && vr < 0.75) ? 15 : 0;

        return clamp(a + b + c);
    }

    /** 52周价位强度: 0=52周最低,100=52周最高。 */
    private static double price52wIntensity(WindowStats s) {
        if (s.hiClose250 <= s.loClose250) return 50;
        return clamp((s.close - s.loClose250) / (s.hiClose250 - s.loClose250) * 100);
    }

    /** 量能强度: 今日成交/20日均量, [0.5,2] → 0-100。 */
    private static double volumeIntensity(WindowStats s) {
        double avg = s.vol20 / 20;
        if (avg <= 0) return Factor.NEUTRAL;
        return clamp((s.volToday / avg - 0.5) / (2 - 0.5) * 100);
    }

    // ═══════════════════════════════════════════════════
    // 艾古理论因子
    // ═══════════════════════════════════════════════════

    /** 原始动量(约半年收益%)。 */
    private static double momentumRaw(WindowStats s) {
        if (s.close120 <= 0) return 0;
        return s.close / s.close120 - 1;
    }

    /** 20日动量(短期趋势)。 */
    private static double momentumRaw20(WindowStats s) {
        if (s.close20 <= 0) return 0;
        return s.close / s.close20 - 1;
    }

    /** 60日动量(中期趋势)。 */
    private static double momentumRaw60(WindowStats s) {
        if (s.close60 <= 0) return 0;
        return s.close / s.close60 - 1;
    }

    /**
     * 反者道之动: 跌幅越深→反弹概率越高。
     * <p>仅下跌才给反转分(上涨的"反转"是下行,非选股信号)。
     * 0=无反转信号, 100=极值待反弹。上涨时返回 0。
     */
    private static double reversalIntensity(double momRaw) {
        if (momRaw >= 0) return 0;              // 上涨不做反转
        double absMom = Math.abs(momRaw);        // e.g. -30% → 0.30
        return clamp(absMom / 0.50 * 100);       // -50% → 满分 100
    }

    /**
     * 庄影吸筹: 缩量窄幅整理 → 突然放量突破。
     *
     * <p>原文前置条件: "缩量之前必须经历充分下跌和放量恐慌释放,
     * 否则缩量可能只是下跌中继"。不满足前置条件时降权 50%。
     *
     * <p>得分 = 前置条件系数 × (振幅收敛分(40) + 量能突破分(40) + 方向分(20)).
     */
    private static double accumulationIntensity(WindowStats s) {
        // ── 前置条件: 过去60日是否有过充分下跌 ──
        double decline60 = s.close60 > 0 ? (s.close - s.close60) / s.close60 : 0;
        double pos250 = s.hi250 > s.lo250 ? (s.close - s.lo250) / (s.hi250 - s.lo250) : 0.5;
        boolean hadDecline = decline60 < -0.10 || pos250 < 0.40;
        double precondition = hadDecline ? 1.0 : 0.5; // 不满足→信号降权50%
        double todayVol = s.volToday;
        double todayClose = s.close;
        double yesterdayClose = s.closePrev;

        // 振幅收敛: 近5日振幅 / 近20日振幅
        double range5 = s.hi5 > 0 ? (s.hi5 - s.lo5) / s.lo5 : 1;
        double range20 = s.hi20 > 0 ? (s.hi20 - s.lo20) / s.lo20 : 1;
        double contraction = range20 > 0 ? 1 - range5 / range20 : 0;

        // 量能突破: 今日量 / 5日均量
        double avgVol5 = s.vol5 / 5;
        double volRatio = avgVol5 > 0 ? todayVol / avgVol5 : 1;

        // 方向
        double dir = yesterdayClose > 0 ? (todayClose - yesterdayClose) / yesterdayClose : 0;

        double score = clamp(contraction * 40)       // 振幅收敛 (0-40)
                     + clamp((volRatio - 1) * 20)     // 量能突破 (0-40)
                     + (dir > 0 ? 20 : dir > -0.01 ? 10 : 0);  // 方向 (0-20)
        return clamp(score * precondition);  // 前置条件降权
    }

    /**
     * 路线图阶段: 基于价格分位、量比、趋势三轴定位。
     * <p>返回 0-80 分: 0=出货, 20=吸筹, 40=试盘, 60=洗盘回踩, 80=主升浪。
     * <p>覆盖全部 (position, volRatio, trend60d) 组合，避免大量股票落入盲区混沌。
     */
    private static double roadmapStage(WindowStats s) {
        double close = s.close;
        double close60d = s.close60;

        // 250日高低
        double hi250 = s.hi250, lo250 = s.lo250;
        double range250 = hi250 - lo250;
        double position = range250 > 0 ? (close - lo250) / range250 : 0.5;

        // 20日 vs 60日均量
        double vol20 = s.vol20 / 20;
        double vol60 = s.vol60 / 60;
        double volRatio = vol60 > 0 ? vol20 / vol60 : 1;

        // 60日涨跌
        double trend60d = close60d > 0 ? (close - close60d) / close60d : 0;

        // ── 分类 (按优先级从高到低) ──

        // 主升浪: 高位 + 放量 + 明显上涨
        if (position > 0.85 && volRatio > 1.2 && trend60d > 0.1) return 80;

        // 出货: 极高位 + 巨量 (无论涨跌, 高位天量是派发信号)
        if (position > 0.90 && volRatio > 1.5) return 0;
        // 高位退潮: 高位 + 缩量 + 不涨 → 追高动力枯竭
        if (position > 0.85 && volRatio < 0.85 && trend60d < 0.05) return 5;

        // 洗盘回踩: 中高位 + 量不萎缩太多 + 窄幅整理
        if (position > 0.70 && volRatio > 0.8 && trend60d < 0.05 && trend60d > -0.10) return 60;

        // 试盘拉升: 中位 + 放量 + 上涨
        if (position > 0.30 && volRatio > 1.0 && trend60d > 0.05) return 40;
        // 中位蓄势: 中位 + 缩量 → 等待突破 (25 分略高于吸筹)
        if (position > 0.30 && position <= 0.85 && volRatio < 0.9) return 25;

        // 吸筹: 低位 + 缩量 (经典底部特征)
        if (position < 0.30 && volRatio < 0.9) return 20;
        // 低位放量启动: 低位 + 放量 + 上涨 → 底部确认, 比普通吸筹更积极
        if (position < 0.30 && volRatio > 1.0 && trend60d > 0) return 30;

        // ── 兜底: 剩余组合用 linear 得分, 避免集中在混沌 10 ──
        // position 越高 + 趋势越弱 + 量能不足 → 越接近 0 (出货)
        // position 越低 + 放量 + 上涨 → 越接近 40 (试盘)
        // 以此避免大量股票都落在同一个 bucket
        return Math.round(clamp((1 - position) * 30 + clamp((volRatio - 0.5) * 20)
            + clamp((trend60d + 0.3) * 30)));
    }

    /**
     * 路线图历史峰值: 近3月 ROADMAP 曾达到的最高阶段。
     *
     * <p>注：曾到过的高度由 PRICE52W 承担（52周价位，原 ROADMAP_PEAK 已合并移除）。
     */
    /**
     * 一二三法则: 检测三段式推进结构，强度越高≈第三波末端（反转前兆）。
     *
     * <p>艾古理论核心：趋势以"三"为周期——三次推进后往往转势。
     * <p>算法：识别近 60 根 K 线的局部峰谷 → 数出完整推进波浪数 → 
     * 第三波末端得分最高（=转势概率最大）。
     * <p>需要 ≥60 根 K 线。
     */
    private static double pattern123Intensity(double[] close, double[] vol, int n) {
        // 找局部峰谷（5日窗口）
        var peaks = new java.util.ArrayList<Integer>();
        var troughs = new java.util.ArrayList<Integer>();
        for (int i = 5; i < n - 5; i++) {
            double cur = close[i];
            boolean isPeak = true, isTrough = true;
            for (int j = i - 5; j <= i + 5; j++) {
                if (j == i) continue;
                double v = close[j];
                if (v >= cur) isPeak = false;
                if (v <= cur) isTrough = false;
            }
            if (isPeak) peaks.add(i);
            if (isTrough) troughs.add(i);
        }
        if (peaks.size() < 3 || troughs.size() < 2) return Factor.NEUTRAL;

        // 检查是否有"低→高→低→高→低→高"的三段推进（上升趋势中的一二三）
        // 简化为：检测最近三个峰是否递升，且中间两个谷也递升
        int pCount = peaks.size();
        int tCount = troughs.size();
        if (pCount < 3 || tCount < 2) return Factor.NEUTRAL;

        int p1 = peaks.get(pCount - 3), p2 = peaks.get(pCount - 2), p3 = peaks.get(pCount - 1);
        double vp1 = close[p1];
        double vp2 = close[p2];
        double vp3 = close[p3];

        // 三峰递升才算完整一二三推进
        if (!(vp1 < vp2 && vp2 < vp3)) return Factor.NEUTRAL;

        // 检查波谷是否也递升（上涨趋势确认）
        var risingTroughs = new java.util.ArrayList<Integer>();
        for (int ti = 0; ti < tCount; ti++) {
            int t = troughs.get(ti);
            if (t > p1 && t < p3) risingTroughs.add(t);
        }
        boolean troughsRising = true;
        for (int i = 1; i < risingTroughs.size(); i++) {
            if (close[risingTroughs.get(i)] < close[risingTroughs.get(i - 1)]) {
                troughsRising = false;
                break;
            }
        }
        double raw = troughsRising
            ? progressExhaustScore(close, vol, n, p1, p2, p3)
            : 40; // 峰递升但谷不递升→结构不完美,中等分

        // ── 三波量能均衡度调制（艾古"三波均匀天量"模式）──
        // "三个阶段尤其前两个阶段的成交量要相对均匀，放量级别大致相当……
        //  只有三波量均衡最稳定，不确定性小。"量能不均衡时末端信号可靠性下降，
        //   向中性 50 收敛；量均衡（天量建仓+均量推进）时强化末端判定。
        int t1 = risingTroughs.isEmpty() ? -1 : risingTroughs.get(0);
        int t2 = risingTroughs.size() > 1 ? risingTroughs.get(risingTroughs.size() - 1) : -1;
        double cv = waveVolumeCv(vol, t1, p2, t2, n);
        if (cv >= 0) { // cv<0 = 波段切分失败，保持原值
            double balance = clamp((0.45 - cv) / 0.30 * 100);      // CV≤0.15→100, ≥0.45→0
            return clamp(50 + (raw - 50) * (0.5 + balance / 100.0 * 0.5));
        }
        return raw;
    }

    /** 第三波进度+透支比综合分（原 PATTERN_123 主逻辑提取）。 */
    private static double progressExhaustScore(double[] close, double[] vol, int n,
                                                int p1, int p2, int p3) {
        {
            double vp1 = close[p1];
            double vp2 = close[p2];
            double vp3 = close[p3];

            // 计算当前位置在第三波中的进度: 越接近第三峰顶部→越接近转势
            double curClose = close[n - 1];
            double wave3Progress = vp2 > 0 ? (curClose - vp2) / (vp3 - vp2) : 0.5;
            // 第三波涨幅相对前两波越大, 透支越严重 → 反转概率越高
            double wave1Size = (vp2 - vp1) / vp1;
            double wave3Size = (vp3 - vp2) / vp2;
            double exhaustionRatio = wave1Size > 0.01 ? wave3Size / wave1Size : 1;

            // 综合分: 第三波进度(40%) + 透支比(60%)
            double progressScore = clamp(Math.min(wave3Progress, 1.5) / 1.5 * 100);
            double exhaustScore = clamp(Math.min(exhaustionRatio, 2.0) / 2.0 * 100);
            return clamp(progressScore * 0.4 + exhaustScore * 0.6);
        }
    }

    /** 三波量能变异系数（第二波 [t1→p2] vs 第三波 [t2→现]）。段缺失返回 -1。 */
    private static double waveVolumeCv(double[] vol, int t1, int p2, int t2, int n) {
        if (t1 < 0 || t2 <= t1 || p2 <= t1 || p2 >= n) return -1;
        double w2 = segAvgVol(vol, t1, p2);
        double w3 = segAvgVol(vol, t2, n - 1);
        if (w2 <= 0 || w3 <= 0) return -1;
        return Math.abs(w3 - w2) / (w3 + w2); // 两样本 CV = |差|/和
    }

    private static double segAvgVol(double[] vol, int from, int to) {
        if (to <= from || from < 0) return 0;
        int hi = Math.min(to, vol.length - 1);
        double s = 0;
        for (int i = from; i <= hi; i++) s += vol[i];
        return s / (hi - from + 1);
    }

    /**
     * 逆击信号: 缩量回调后放量突破关键阻力位。
     *
     * <p>艾古理论核心概念——多头/空头逆击（counter-strike）: 
     * 回调是"假摔"，真正的方向在逆击时刻确认。
     * <p>算法：
     * <ol>
     *   <li>检测近20日是否有缩量回调（价跌 + 量缩）</li>
     *   <li>近5日是否有放量突破（价涨 + 量增 + 突破近期高点或压力位）</li>
     *   <li>得分 = 回调深度(0-30) + 突破力度(0-40) + 量能确认(0-30)</li>
     * </ol>
     * <p>需要 ≥20 根 K 线。
     *
     * <p><b>口径说明（2026-10-20 语义审计）</b>：回调深度分（0-30）是<b>可选加分项</b>——
     * 20 日腿上涨时回调分为 0，仅"突破力度(20+突破幅度×20) + 量能确认(0-30)"两项即可
     * 越过 aigu 门控的 50 分线。实测回测入场群体约 84% 的 20 日腿是<b>上涨</b>而非下跌，
     * 故本因子实际测的是<b>突破-放量强度</b>，<b>不是"阴出后阳现"</b>；"突破"的参照物是
     * 20 日回调期高点（上升趋势里即"创新高"）。当"阴出后阳现"用会误判。
     */
    private static double counterStrikeIntensity(double[] close, double[] high, double[] vol, int n) {
        int lookback = Math.min(20, n);

        // 阶段1: 近 20→5 日（回调期）—— 价跌 + 量缩
        double pullbackStart = close[n - lookback];
        double pullbackEnd = close[n - 5];
        double pullbackReturn = pullbackStart > 0 ? (pullbackEnd - pullbackStart) / pullbackStart : 0;

        double volEarly = 0, volLate = 0;
        for (int i = n - lookback; i < n - lookback + 5; i++) volEarly += vol[i];
        for (int i = n - 10; i < n - 5; i++) volLate += vol[i];
        volEarly /= 5; volLate /= 5;
        boolean volContracting = volEarly > 0 && volLate < volEarly * 0.85; // 量缩15%+

        // 阶段2: 近 5 日（逆击期）—— 价涨 + 放量
        double strikeStart = close[n - 5];
        double strikeEnd = close[n - 1];
        double strikeReturn = strikeStart > 0 ? (strikeEnd - strikeStart) / strikeStart : 0;

        double volStrike = 0, volStrikeAvg = 0;
        for (int i = n - 5; i < n; i++) volStrike += vol[i];
        for (int i = n - 20; i < n - 5; i++) volStrikeAvg += vol[i];
        volStrike /= 5; volStrikeAvg /= 15;
        double volBurst = volStrikeAvg > 0 ? volStrike / volStrikeAvg : 1;

        // 找到回调期内最高价（阻力位）
        double resistanceHigh = 0;
        for (int i = n - lookback; i < n - 5; i++) {
            double h = high[i];
            if (h > resistanceHigh) resistanceHigh = h;
        }

        // ── 打分 ──
        double score = 0;

        // 回调深度分 (0-30): 跌得越深反弹越有意义，但跌幅>15%就太重了
        if (pullbackReturn < 0 && pullbackReturn > -0.15 && volContracting) {
            score += clamp(Math.abs(pullbackReturn) / 0.15 * 30);
        } else if (pullbackReturn < -0.15) {
            score += 10; // 跌太深, 逆击可靠性下降
        }

        // 突破力度分 (0-40): 突破阻力位 + 涨幅
        if (strikeReturn > 0 && strikeEnd > resistanceHigh) {
            double breakPct = resistanceHigh > 0 ? (strikeEnd - resistanceHigh) / resistanceHigh : 0;
            score += clamp(20 + breakPct / 0.03 * 20); // 突破阻力位基础20分, 每超1%+6.7分
        } else if (strikeReturn > 0.02) {
            score += clamp(strikeReturn / 0.08 * 20); // 涨幅不错但未破阻力位
        }

        // 量能确认分 (0-30): 逆击期放量越明显越好
        if (volBurst > 1.3) {
            score += clamp(30);
        } else if (volBurst > 1.0) {
            score += clamp((volBurst - 1.0) / 0.3 * 30);
        } else {
            score += 5; // 没放量, 微量分
        }

        return clamp(score);
    }

    // ═══════════════════════════════════════════════════
    // 技术指标
    // ═══════════════════════════════════════════════════

    // ═══════════════════════════════════════════════════
    // 基础工具
    // ═══════════════════════════════════════════════════

    private record Fund(Double roe, Double eps, Double bps, Double grossMargin,
                         Double netMargin, Double debtRatio, Double currentRatio,
                         Double revenue, Double netProfit, Double totalEquity,
                         Double netProfitYoy) {}

    /** 预解析的基本面行：reportDate + Fund 对象 + 原始 JSON（深度质量字段用）。 */
    private record FundLine(LocalDate reportDate, LocalDate announceDate, Fund fund, String rawJson) {}

    private static Fund parseFund(String json) {
        try {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
            Double roe = dbl(o, "roe");
            Double eps = dbl(o, "eps");
            Double bps = dbl(o, "bps");
            Double grossMargin = dbl(o, "grossMargin");
            Double netMargin = dbl(o, "netMargin");
            Double debtRatio = dbl(o, "debtRatio");
            Double currentRatio = dbl(o, "currentRatio");
            Double revenue = dbl(o, "revenue");
            Double netProfit = dbl(o, "netProfit");
            Double totalEquity = dbl(o, "totalEquity");
            Double netProfitYoy = dbl(o, "netProfitYoy");

            // 旧回填数据缺 bps/grossMargin/netMargin/debtRatio/currentRatio。
            // 不加推导 — 缺失=中性50，引入推导噪声比中性更危险。

            return new Fund(roe, eps, bps, grossMargin, netMargin,
                debtRatio, currentRatio, revenue, netProfit, totalEquity, netProfitYoy);
        } catch (Exception e) { return null; }
    }

    private static Double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return null;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return null; }
    }

    /** 规模强度: log10 归一化, [10M=0, 1T=100]。 */
    private static double scaleIntensity(double amount) {
        // 10M=7, 100M=8, 1B=9, 10B=10, 100B=11, 1T=12
        double log10 = Math.log10(Math.max(amount, 1e7));
        return clamp((log10 - 7) / 5 * 100);
    }

    /**
     * 空头逆击/杀伤: 走势良好 → 放量不涨/放量长阴。
     *
     * <p>原文："越是明确的买点越应及时回避风险"
     * "有杀伤力的空头形态：此前走势良好，突然放量长阴，必须考虑出局"
     *
     * <p>算法:
     * <ol>
     *   <li>前期走势分(0-30): 近20日动量越强, 多头越"得意", 空头逆击越有杀伤力</li>
     *   <li>空头出击分(0-50): 近3日出现放量滞涨/放量长阴</li>
     *   <li>位置分(0-20): 高位比低位更具杀伤力</li>
     * </ol>
     * <p>需要 ≥20 根 K 线。
     */
    private static double bearStrikeIntensity(WindowStats s, double[] close, double[] high, double[] vol) {
        int n = s.n;
        double score = 0;

        // ── 前期走势: 多头是否"气势正盛" ──
        double mom20 = s.close20 > 0 ? (s.close - s.close20) / s.close20 : 0;
        int upDays = s.upDays5;

        boolean trendGood = mom20 > 0.05 && upDays >= 3; // 20日涨超5%+近5日多数收涨
        if (trendGood) {
            score += Math.min(30, (int)(mom20 / 0.15 * 30)); // 涨15%→满分30
        } else if (mom20 > 0) {
            score += 5; // 微涨, 逆击杀伤力弱
        }

        // ── 空头出击: 近3日放量不涨或放量长阴 ──
        double volRatio = s.vol20 > 0 ? (s.vol3 / 3) / (s.vol20 / 20) : 1;

        double ret3d = n >= 4 && close[n - 4] > 0 ? (s.close - close[n - 4]) / close[n - 4] : 0;

        // 放量长阴: 量比>1.3 且 3日跌超3%
        if (volRatio > 1.3 && ret3d < -0.03) {
            score += Math.min(50, 30 + Math.abs(ret3d) / 0.06 * 20); // 跌6%→满分50
        }
        // 放量滞涨: 量比>1.3 且 3日涨跌<1%
        else if (volRatio > 1.3 && Math.abs(ret3d) < 0.01) {
            score += 30;
        }
        // 放量微涨(可疑): 量比>1.2 且 涨<2%
        else if (volRatio > 1.2 && ret3d > 0 && ret3d < 0.02) {
            score += 15;
        }
        // 无空头出击 → score 维持趋势分(有趋势无出击=弱势空头信号, 给低分)
        else if (!trendGood) {
            return NEUTRAL; // 既无趋势也无出击, 完全无信号
        }

        // ── 位置加成: 高位空头逆击杀伤力更大 ──
        double hi20 = s.hi20;
        double pos = hi20 > 0 ? s.close / hi20 : 0.5;
        if (pos > 0.95) score += 20;      // 接近20日高点 → 最高杀伤
        else if (pos > 0.85) score += 10;

        return clamp(score);
    }

    /**
     * 量价方向: 区分九种量价形态，正=价涨量缩(缩量上涨), 负=价跌量增(放量下跌)。
     *
     * <p>原文九宫格: 放量/缩量/均量 × 上涨/下跌/盘整。
     * 艾古认为"缩量上涨=虚中之实有妙用", "放量下跌"的性质取决于位置。
     *
     * <p>算法: 近5日价格变化率 vs 量变化率, 方向分 = sign(价变) × (1 - sign(价变×量变)) × 背离强度。
     * <ul>
     *   <li>+100 = 价涨量缩 (最大正背离)</li>
     *   <li>0 = 价量同向 (无背离)</li>
     *   <li>-100 = 价跌量增 (最大负背离)</li>
     * </ul>
     */
    private static double volPriceDirection(WindowStats s) {
        if (s.close5 <= 0) return NEUTRAL;
        double pChg = (s.close - s.close5) / s.close5;

        double vAvg5 = s.vol5 / 5;
        double vAvg20 = s.vol20 / 20;
        if (vAvg20 <= 0) return NEUTRAL;
        double vChg = (vAvg5 - vAvg20) / vAvg20;

        // 价量同向→0, 价涨量缩→+强度, 价跌量增→-强度
        double div = pChg - vChg;            // 正=价涨量缩, 负=价跌量增
        double strength = Math.abs(div) * 150; // 背离绝对值 0-100
        double sign = div > 0 ? 1 : div < 0 ? -1 : 0;
        return clamp(NEUTRAL + sign * clamp(strength) * 0.5); // 映射到 0-100, 50=中性
    }

    /**
     * 量均匀度: 近20日量能变异系数。越低越均匀 = 越健康。
     *
     * <p>原文: "强势上涨匀速匀量，无死地也。空头无处借力，无法产生转势力量。
     * 必待匀速或匀量状态被打破，然后乃变生也。"
     *
     * <p>算法: CV = stddev(近20日量) / mean(近20日量).
     * CV=0(完美均匀)→100分, CV>0.5(极不均匀)→0分。
     */
    private static double volumeUniformity(WindowStats s) {
        double avg = s.vol20 / 20;
        if (avg <= 0) return NEUTRAL;
        double var = (s.volSq20 - s.vol20 * s.vol20 / 20) / 20;
        double cv = Math.sqrt(Math.max(0, var)) / avg;
        return clamp((0.5 - cv) / 0.35 * 100);
    }

    /**
     * 双向背离: "缩量上涨 → 放量下跌 → 止跌成功" 三段式模式检测。
     *
     * <p>原文: "形成上升通道后缩量上涨→下跌放量→止跌成功。
     * 否定之否定是肯定，即是量价最佳配合。"
     *
     * <p>算法: 近30根K线，检测三段:
     * <ol>
     *   <li>上升段: 连续3-8根，价格趋势向上 + 量缩</li>
     *   <li>下跌段: 连续2-5根，价格下跌 + 放量</li>
     *   <li>止跌段: 最近1-3根，止跌或小幅反弹 + 量缩</li>
     * </ol>
     */
    private static double bidirDivergence(double[] close, double[] vol, int n) {
        int end = n - 1, start = Math.max(0, n - 30);
        if (end - start < 8) return NEUTRAL;

        // 阶段3: 止跌
        double closeEnd = close[end];
        double close2d = close[Math.max(0, end - 2)];
        double ret2d = close2d > 0 ? (closeEnd - close2d) / close2d : 0;
        double volEnd = vol[end];
        double volAvg3 = 0;
        for (int i = Math.max(0, end - 2); i <= end; i++) volAvg3 += vol[i];
        volAvg3 /= 3;
        boolean stabilized = Math.abs(ret2d) < 0.03 && volEnd < volAvg3;
        if (!stabilized) return NEUTRAL;

        // 阶段2: 放量下跌
        int fallEnd = -1, fallStart = -1;
        for (int i = end - 3; i >= start + 3; i--) {
            double c1 = close[i];
            double c2 = close[i - 3];
            double ret = c2 > 0 ? (c1 - c2) / c2 : 0;
            double vi = vol[i];
            double vAvg5 = 0;
            for (int j = Math.max(0, i - 4); j <= i; j++) vAvg5 += vol[j];
            vAvg5 /= 5;
            if (ret < -0.02 && vi > vAvg5 * 1.2) {
                fallEnd = i;
                for (int j = i - 1; j >= start; j--) {
                    double cj = close[j];
                    double cj1 = close[Math.max(0, j - 1)];
                    if (cj1 > 0 && cj > cj1) { fallStart = j + 1; break; }
                }
                if (fallStart < 0) fallStart = i - 2;
                break;
            }
        }
        if (fallEnd < 0) return NEUTRAL;

        // 阶段1: 缩量上涨
        for (int i = fallStart - 1; i >= start + 3; i--) {
            double c1 = close[i];
            double c2 = close[i - 3];
            double ret = c2 > 0 ? (c1 - c2) / c2 : 0;
            double vi = vol[i];
            double vAvg5 = 0;
            for (int j = Math.max(0, i - 4); j <= i; j++) vAvg5 += vol[j];
            vAvg5 /= 5;
            if (ret > 0.02 && vi < vAvg5 * 0.85) {
                double score = 50 + clamp((0.03 - Math.abs(ret2d)) / 0.03 * 30);
                return clamp(score);
            }
        }
        return NEUTRAL;
    }

    /**
     * 空头藏身处: 上方套牢+获利+恐慌三重压力指数。
     *
     * <p>原文: "一切空头藏身之地必不出三处：获利盘(贪婪)、套牢盘(恐惧)、
     * 恐慌盘(麻木)。三处之外，别无它处。"
     *
     * <p>三部分:
     * <ol>
     *   <li>获利盘压力(0-40): 当前价 vs 60日量加权均价, 价越高获利盘越重</li>
     *   <li>套牢盘压力(0-40): 近120日高于当前价的成交量占比, 占比越大套牢越重</li>
     *   <li>恐慌盘印记(0-20): 近10日出现过放量暴跌</li>
     * </ol>
     * <p>高分=上方空头压力重, 不宜做多（等空头消耗殆尽再进）。
     */
    private static double sellerOverhang(WindowStats s, double[] close, double[] high, double[] vol) {
        int n = s.n;
        double closeNow = s.close;
        if (closeNow <= 0) return NEUTRAL;

        // ── A. 获利盘压力 (0-40): 高于60日VWAP的程度 ──
        double vwap60 = s.vwap60;
        double profitPct = vwap60 > 0 ? (closeNow - vwap60) / vwap60 : 0;
        double profitScore = clamp(Math.max(0, profitPct) / 0.30 * 40); // 30%溢价=满分

        // ── B. 套牢盘压力 (0-40): 120日内高于当前价的量占比 ──
        double volAbove = s.volAbove120;
        double volTotal = s.vol120;
        double trappedRatio = volTotal > 0 ? volAbove / volTotal : 0;
        double trappedScore = trappedRatio * 40;

        // ── C. 恐慌盘印记 (0-20): 近10日有过放量暴跌 ──
        boolean panicPrint = false;
        double vAvg = s.vol20 / 20;
        for (int i = Math.max(1, n - 9); i < n; i++) {
            double ret = close[i] / close[i - 1] - 1;
            if (ret < -0.05 && vol[i] > vAvg * 1.5) { panicPrint = true; break; }
        }
        double panicScore = panicPrint ? 20 : 0;

        return clamp(profitScore + trappedScore + panicScore);
    }

    /**
     * 有效放量: 放量是否发生在空头集结处并被多头消化。
     *
     * <p>原文: "有效放量是多头有效歼灭空头有生力量的重要标志……如果空头虚弱，
     * 则多头放量虚假，击无可击，重拳击在棉花上……所谓无端放量不怀好意。"
     * 空头集结处唯二: 套牢盘集中区(上方)、获利盘集中区(低位浅利即抛)。
     *
     * <p>打分:
     * <ol>
     *   <li>放量强度(0-50): 3日均量/20日均量，1.2x 以下无攻击性</li>
     *   <li>攻击目标(0-30): 上方套牢密度≥25% → 攻坚放量有效(满分30)；
     *       低位(250日&lt;35%分位)放量上攻 → 底部天量建仓同样有效(25分)；
     *       中间无阻力地带 → 打折(8分, 无端放量)</li>
     *   <li>方向确认(0-20): 放量上攻=歼灭战(20)；滞涨可疑(8)；
     *       高位放量下跌=派发(0)</li>
     * </ol>
     * <p>需要 ≥120 根 K 线（volAbove120/vol120）。
     */
    private static double effectiveVolume(WindowStats s, double[] close) {
        int n = s.n;

        // A. 放量强度 (0-50)
        double vr = s.vol20 > 0 ? (s.vol3 / 3.0) / (s.vol20 / 20.0) : 1;
        double burst = clamp((vr - 1.2) / 1.3 * 50);

        // B. 攻击目标 (0-30)
        double pos250 = s.hi250 > s.lo250 ? (s.close - s.lo250) / (s.hi250 - s.lo250) : 0.5;
        double trapped = s.vol120 > 0 ? s.volAbove120 / s.vol120 : 0;

        // C. 方向确认 (0-20)
        double r3 = n >= 4 && close[n - 4] > 0 ? (s.close - close[n - 4]) / close[n - 4] : 0;

        double zone;
        if (trapped >= 0.25) {
            zone = clamp(trapped / 0.45 * 30);          // 上方套牢密集 → 攻坚战
        } else if (pos250 < 0.35 && r3 > 0) {
            zone = 25;                                   // 低位天量上攻 → 建仓模式
        } else {
            zone = 8;                                    // 无端地带 → 打折
        }

        double dir;
        if (r3 > 0.01) dir = 20;
        else if (r3 > -0.02) dir = 8;
        else dir = pos250 > 0.70 ? 0 : 4;               // 高位放量跌 = 派发嫌疑

        return clamp(burst + zone + dir);
    }

    /**
     * 量K线结构: 把平滑成交量当作独立序列做形态分析（艾古"量的K线化"）。
     *
     * <p>原文: "如果把成交量以K线的方法做成图，并以K线分析的方法来分析成交
     * 规律对价格变化的影响……它的可靠性甚至是和价格的K线分析方法一样的。
     * 有句话说量胜于价，量是不传之秘。"
     *
     * <p>两个维度:
     * <ol>
     *   <li>量箱体突破(0-60): 前30日平滑量构成窄箱体(&lt;40%)且近3日突破箱顶
     *       → 价格未动量先动，庄影进场的第一信号；箱体内→中性</li>
     *   <li>量势健康度(0-40): 近10日均量/前30日均量 — 温和抬升(1.0-1.6x)
     *       最健康(持续进场)；爆增(&gt;2.2x)=透支，骤缩(&lt;0.7x)=离场</li>
     * </ol>
     * <p>需要 ≥60 根 K 线。与 EFFECTIVE_VOLUME 互补：后者问"放量打没打到人"，
     * 本因子问"量自己的走势处于什么形态阶段"。
     */
    private static double volumeStructure(WindowStats s, double[] vol) {
        int n = s.n;
        if (n < 60) return NEUTRAL;

        // 5 日平滑量序列（步长 1）
        int m = n - 4;
        double[] sm = new double[m];
        for (int i = 0; i < m; i++) {
            double sum = 0;
            for (int j = i; j < i + 5; j++) sum += vol[j];
            sm[i] = sum / 5;
        }

        // A. 量箱体突破 (0-60): 箱体取 [m-35, m-6)，最新 3 个平滑点为突破候选
        double pHi = -Double.MAX_VALUE, pLo = Double.MAX_VALUE, pSum = 0;
        int pCount = 0;
        for (int i = Math.max(0, m - 35); i <= m - 6; i++) {
            pHi = Math.max(pHi, sm[i]);
            pLo = Math.min(pLo, sm[i]);
            pSum += sm[i];
            pCount++;
        }
        double boxScore = 10;
        if (pCount > 0 && pLo > 0) {
            double boxRange = (pHi - pLo) / pLo;
            double boxMean = pSum / pCount;
            double latest = Math.max(sm[m - 1], Math.max(sm[m - 2], sm[m - 3]));
            boolean narrow = boxRange < 0.40;
            boolean brokeOut = latest > pHi * 1.25;
            if (narrow && brokeOut) boxScore = clamp(40 + (0.40 - boxRange) / 0.40 * 20); // 40-60
            else if (brokeOut) boxScore = 35;             // 无箱体裸突破 → 次强
            else if (narrow) boxScore = 25;               // 蓄势未发
        }

        // B. 量势健康度 (0-40): 近10日 vs 前30日 均量比
        double recent = 0, prior = 0;
        int rc = 0, pc = 0;
        for (int i = m - 10; i < m; i++) { recent += sm[i]; rc++; }
        for (int i = Math.max(0, m - 40); i < m - 10; i++) { prior += sm[i]; pc++; }
        double trendScore = 12;
        if (rc > 0 && pc > 0 && prior > 0) {
            double ratio = (recent / rc) / (prior / pc);
            if (ratio >= 1.0 && ratio <= 1.6) trendScore = clamp((ratio - 1.0) / 0.6 * 25 + 15); // 15-40
            else if (ratio > 1.6 && ratio <= 2.2) trendScore = 25;  // 偏热但可用
            else if (ratio > 2.2) trendScore = 8;                   // 爆量透支
            else if (ratio >= 0.7) trendScore = 18;                 // 温和缩量(洗盘特征)
            // <0.7 骤缩 → 维持 12 低分
        }

        return clamp(boxScore * 0.6 + trendScore * 0.4);
    }

    /**
     * 动量高潮/消耗性末端: 急涨+爆量+加速→趋势终结风险。
     *
     * <p>原文: "突破即是末路"、"加速上升见头"。
     * "突破性长阳=有杀伤力，消耗性长阳=最后一搏，趋势终结"。
     *
     * <p>检测四条件:
     * <ol>
     *   <li>近期涨幅过大(0-30): 10日涨>15%→30分</li>
     *   <li>量能极端(0-25): 3日均量>20日均量×2→25分</li>
     *   <li>加速度(0-25): 5日动量-20日动量→加速越猛分越高</li>
     *   <li>衰竭确认(0-20): 近3日量缩价滞/反转</li>
     * </ol>
     * <p>高分=趋势末端, 不适合追高。
     */
    private static double momentumClimax(double[] close, double[] vol, int n) {
        double closeNow = close[n - 1];
        double score = 0;

        // 1. 近期涨幅
        double close10 = close[Math.max(0, n - 10)];
        double ret10 = close10 > 0 ? (closeNow - close10) / close10 : 0;
        if (ret10 > 0.15) score += 30;
        else if (ret10 > 0.10) score += 20;
        else if (ret10 > 0.05) score += 10;

        // 2. 量能极端
        double vol3 = 0, vol20 = 0;
        for (int i = n - 3; i < n; i++) vol3 += vol[i];
        for (int i = Math.max(0, n - 20); i < n; i++) vol20 += vol[i];
        vol3 /= 3; vol20 /= Math.min(20, n);
        double volBurst = vol20 > 0 ? vol3 / vol20 : 1;
        if (volBurst > 2.0) score += 25;
        else if (volBurst > 1.5) score += 15;
        else if (volBurst > 1.2) score += 5;

        // 3. 加速度: 5日动量 vs 20日动量
        double close5 = close[Math.max(0, n - 5)];
        double ret5 = close5 > 0 ? (closeNow - close5) / close5 : 0;
        double ret20 = close10 > 0 ? (closeNow - close10) / close10 : 0;
        double accel = ret5 - (ret20 * 0.25); // 5日动量 vs 20日年化
        if (accel > 0.08) score += 25;
        else if (accel > 0.04) score += 15;
        else if (accel > 0.02) score += 5;

        // 4. 衰竭确认: 近3日量缩且价格停滞/反转
        double ret3d = close[n - 4];
        double ret3 = ret3d > 0 ? (closeNow - ret3d) / ret3d : 0;
        double vol3d = 0, vol3dAvg = 0;
        for (int i = n - 3; i < n; i++) vol3d += vol[i];
        for (int i = n - 8; i < n - 3; i++) vol3dAvg += vol[i];
        vol3d /= 3; vol3dAvg /= 5;
        boolean exhausting = (Math.abs(ret3) < 0.02 || ret3 < 0)
                           && vol3dAvg > 0 && vol3d < vol3dAvg * 0.8;
        if (exhausting) score += 20;

        return clamp(score);
    }

    /**
     * 地平线距离: 当前价 vs 250日EMA，红牌/黑牌分界线。
     *
     * <p>原文: "先走完地平线下全部下跌7个黑牌阶段，才会突破地平线"。
     * 地平线 = 250EMA，价格在其上为红牌牛市，其下为黑牌熊市。
     *
     * <p>输出 0-100: 50=正好在线, >50=红牌区(牛市), <50=黑牌区(熊市)。
     */
    private static double horizonDistance(WindowStats s) {
        double close = s.close;
        if (close <= 0) return NEUTRAL;

        double ema = s.ema250;
        if (ema <= 0) return NEUTRAL;

        double dist = (close - ema) / ema; // -1.0 ~ +∞
        // dist=-0.5 → 完全在地平线下 → 0分
        // dist=0   → 正好在线 → 50分
        // dist=0.5 → 在线上一半 → 100分
        return clamp(NEUTRAL + dist / 0.5 * NEUTRAL);
    }

    /**
     * 横盘整理: 检测窄幅+持续+地量的整理阶段。
     *
     * <p>原文: "得横盘者得天下"——黑4磨底横盘和红4中期震荡是艾古最看重的阶段。
     *
     * <p>三条件:
     * <ol>
     *   <li>窄幅: 60日(max/min - 1) < 15%</li>
     *   <li>持续: 60日内无单日涨跌>5%的极端波动</li>
     *   <li>地量: 60日均量 < 120日均量 × 0.7</li>
     * </ol>
     * 三项全满足→80-100, 两项→50-70, 一项→20-40, 零项→0-10。
     */
    private static double consolidationZone(WindowStats s, double[] close) {
        int n = s.n;

        // A. 窄幅（60日 max/min）
        double hi = s.hi60, lo = s.lo60;
        double range = lo > 0 ? (hi - lo) / lo : 1;
        boolean narrow = range < 0.15;

        // B. 无极端波动
        boolean stable = true;
        for (int i = n - 60 + 1; i < n; i++) {
            double prev = close[i - 1];
            double cur = close[i];
            if (prev > 0 && Math.abs(cur / prev - 1) > 0.05) { stable = false; break; }
        }

        // C. 地量（60日均量 < 120日均量 × 0.7）
        double avg60 = s.vol60 / 60;
        double avg120 = s.vol120 / 120;
        boolean lowVol = avg120 > 0 && avg60 < avg120 * 0.7;

        int count = (narrow ? 1 : 0) + (stable ? 1 : 0) + (lowVol ? 1 : 0);
        return switch (count) {
            case 3 -> clamp(80 + (0.15 - range) / 0.15 * 20); // 越窄越高
            case 2 -> clamp(50 + (narrow ? 10 : 0) + (lowVol ? 10 : 0));
            case 1 -> 20;
            default -> 5;
        };
    }

    /**
     * 北斗七星浪位: 在7浪循环中的当前位置。
     *
     * <p>基于"地平线上下 + 横盘锚点 + 峰谷计数"的混合定位:
     * <ul>
     *   <li>黑牌区(地平线下): 0-50。0-20=下跌推进, 30-50=横盘/底部确认</li>
     *   <li>红牌区(地平线上): 50-100。60-75=启动+主升前, 80-90=主升浪, 90-95=风险区</li>
     * </ul>
     *
     * <p>算法:
     * <ol>
     *   <li>计算地平线距离，决定红/黑牌区</li>
     *   <li>检测是否处于横盘（CONSOL_ZONE高分→锁定黑4/红4）</li>
     *   <li>通过价格相对地平线的位置+动量强弱，估算浪位</li>
     *   <li>输出转换为买入适配度：最佳区间(横盘/红3-4)→80-100，风险区(黑1-3/红6-7)→10-40</li>
     * </ol>
     */
    private static double wavePosition(WindowStats s, double bullRelax) {
        double close = s.close;

        // 1. 地平线（WindowStats.ema250，与原实现逐日递推等价）
        double ema = s.ema250;
        if (ema <= 0) return NEUTRAL;
        double horizonDist = (close - ema) / ema;
        boolean aboveHorizon = horizonDist > 0;

        // 2. 横盘检测
        double range60 = s.lo60 > 0 ? (s.hi60 - s.lo60) / s.lo60 : 1;
        boolean isConsolidating = range60 < 0.18 && s.vol120 > 0 && s.vol60/60 < s.vol120/120 * 0.75;

        // 3. 动量
        double mom20 = s.close20 > 0 ? (close - s.close20) / s.close20 : 0;
        double mom60 = s.close60 > 0 ? (close - s.close60) / s.close60 : 0;

        // 4. 计算原始浪位 0-100
        double raw;
        if (aboveHorizon) {
            if (isConsolidating) raw = 70;                          // 红4洗盘
            else if (horizonDist > 0.5 && mom20 > 0.08) raw = 90;  // 红5末升
            else if (horizonDist > 0.3 && mom20 > 0.05) raw = 80;  // 红5主升
            else if (mom60 > 0.15) raw = 70;                        // 红3主升
            else if (mom20 < -0.05) raw = 95;                       // 红6-7见顶
            else raw = 60;                                           // 红1-2启动
        } else {
            if (isConsolidating) raw = 40;                          // 黑4横盘
            else if (mom60 < -0.15 && mom20 < -0.03) raw = 10;     // 黑1-3主跌
            else if (mom20 > 0.03 && horizonDist > -0.2) raw = 50; // 黑6-7底确认
            else if (horizonDist < -0.4) raw = 20;                  // 黑5末跌
            else raw = 35;                                           // 黑2-3
        }

        // 5. 转换为买入适配度: 最佳区间40-75 → 高分, 两端 → 低分
        // raw=40-75(横盘→红4) → favorability 80-100
        // raw=75-90(红5主升/末升) → 线性降 100→40 — 2026-08 修复: 原 else 分支把 75-90 clamp 成满分,
        //   导致 52 周新高主升末段股(药明康德 raw=90)拿浪位满分被误选
        //   牛市放宽(bullRelax<1): 基准120日动量强(>15%)时降分减半 — 牛市高位主升末段仍是主升浪, 过度降分误杀
        // raw>90(红6-7见顶) → 40-10
        // raw<30(下跌) → 10-40
        double favorability;
        if (raw >= 40 && raw <= 75) {
            favorability = 80 + (raw - 40) / 35.0 * 20; // 80-100
        } else if (raw < 30) {
            favorability = 10 + raw / 30.0 * 30;          // 10-40
        } else if (raw > 90) {
            favorability = 40 - (raw - 90) / 10.0 * 30;  // 40→10
        } else if (raw > 75) {
            favorability = 100 - (raw - 75) / 15.0 * 60 * bullRelax; // 红5末升: 75→100, 90→40(熊)/70(牛)
        } else {
            favorability = 40 + (raw - 30) / 10.0 * 40;  // 30-40 → 40-80
        }
        return clamp(favorability);
    }

    /** 牛市放宽系数: 基准(000905)120日动量 >15% → 0(牛市完全不降分, 恢复原始红5末升高分), 否则 1.0。
     *  2026-08-20 实验: 阈值 15%→5% 负优化(全程 aigu +156.09%→+59.24%, value -73pp, garp -47pp, momentum -12pp;
     *  2025 段 aigu 略升但 garp -24pp / momentum -11pp), 已回退 15%。 */
    private double bullRelax(LocalDate asOf) {
        return benchmarkMomentum(asOf) > 0.15 ? 0.0 : 1.0;
    }

    private static double clamp(double v) {
        return Math.max(0, Math.min(100, v));
    }

    private static final double NEUTRAL = Factor.NEUTRAL;
}
