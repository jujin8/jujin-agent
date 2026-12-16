package com.jujin.agent.quant.factor;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.market.port.FundamentalsRefreshPort;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;

import com.jujin.agent.quant.factor.FactorMath.WindowStats;
import static com.jujin.agent.quant.factor.FactorMath.*;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.FactorPoint;
import com.jujin.agent.storage.port.MarginRecord;
import com.jujin.agent.storage.port.Snapshot;
import com.jujin.agent.storage.port.ValuationRecord;
import com.jujin.agent.storage.port.FundamentalPort;
import com.jujin.agent.storage.port.ValuationPort;
import com.jujin.agent.storage.port.MarginPort;
import com.jujin.agent.storage.port.ConsensusPort;
import com.jujin.agent.storage.port.AdjFactorPort;

/**
 * 因子取数层 — {@link FactorEngine} 需要的全部原始数据在这里取齐。
 *
 * <p><b>为什么单独成类</b>：引擎同时负责"取数"与"编排"，两者混在一起时，
 * 失败语义无处安放（哪一步可以降级、哪一步必须上报只能靠读实现猜）。
 * 抽出来之后，取数策略集中在本类，{@link FactorEngine#computeWithData} 只做纯内存运算。
 *
 * <p><b>两种取数模式</b>：
 * <ul>
 *   <li>{@link #loadWindow} — 单日路径（{@link FactorEngine#compute}）：三路缓存逐次查询。</li>
 *   <li>{@link #preloadRange} + {@link #windowAt} — 批量路径（{@link FactorEngine#computeBatch}）：
 *       每股票一次 IO 加载全量 K 线/基本面/三路缓存，之后逐日在内存里切片。</li>
 * </ul>
 *
 * <p><b>失败语义（与负责人确认，按此实现）</b>：
 * <ul>
 *   <li>K 线（{@code klineStore.query}）与财报（{@code finDataStore.queryHistory}）读取失败
 *       <b>向上抛</b> —— 没有这两样算不出因子，静默降级等于产出错误分数。</li>
 *   <li>真实价（{@code queryRaw}）失败 → 该日 {@code rawClose = NaN}（估值因子回退前复权，
 *       与"当日无真实价"同一口径）。</li>
 *   <li>一致预期 / 两融 / 估值三路缓存失败 → 返回空 List（对应因子当日缺失）。
 *       降级事实写在返回值里（空 List / NaN），不吞异常假装成功。</li>
 * </ul>
 *
 * <p>Freeway 约定: 构造函数 {@code @Inject} 在 {@link FactorEngine} 侧完成装配。
 */
final class FactorDataLoader {

    private static final Logger LOG = LoggerFactory.getLogger(FactorDataLoader.class);

    /** 限制并发 H2 查询数（连接池很小，VT 太多会撑爆）。 */
    private static final java.util.concurrent.Semaphore H2_QUOTA = new java.util.concurrent.Semaphore(
        Math.max(2, Runtime.getRuntime().availableProcessors()));

    /** 从 {@link FactorEngine#MAX_REQUIRED_BARS} 推导的日历日回看窗口。250 交易日 ≈ 365 日历日。 */
    private static final int LOOKBACK_CALENDAR_DAYS = FactorEngine.MAX_REQUIRED_BARS * 2;  // 500天，含周末假日余量

    /**
     * 送转跳变判定比：单次除权因子跳变超 15% 视为股数变动（10送1.5 及以上）。
     * 纯现金分红（A 股股息率极少超 10%）不动 —— 多数股票恒返回原数组，无影响。
     */
    private static final double SPLIT_JUMP_RATIO = 1.15;

    /** 相对强度基准 — 中证500（000905，全市场代表），index 子目录。 */
    private static final String REL_MOMENTUM_BENCHMARK = "000905";

    private final KlineReadPort klineStore;
    private final FundamentalPort finDataStore;
    private final FundamentalsRefreshPort fundamentalsRefreshService;
    private final AdjFactorPort adjFactorStore;
    private final ConsensusPort consensusCache;
    private final MarginPort marginCache;
    private final ValuationPort valuationCache;

    /**
     * 设为 true 时该线程的所有取数仅用本地缓存数据，不发起网络请求（预计算/回测补算用）。
     *
     * <p>ThreadLocal 而非全局标志（修复）：取数器是 IoC 单例，两个并发回测补算
     * 共享同一实例 — 全局 volatile 下 A 的 finally setCacheOnly(false) 会把 B 的补算
     * 切回非缓存模式，B 可能触发 FundamentalsRefreshPort.ensureFresh 网络调用，
     * 破坏"回测零网络"契约。compute 在调用线程内同步执行，ThreadLocal 语义安全。
     */
    private final ThreadLocal<Boolean> cacheOnlyLocal = ThreadLocal.withInitial(() -> Boolean.FALSE);

    FactorDataLoader(KlineReadPort klineStore,
                     FundamentalPort finDataStore,
                     FundamentalsRefreshPort fundamentalsRefreshService,
                     AdjFactorPort adjFactorStore,
                     ConsensusPort consensusCache,
                     MarginPort marginCache,
                     ValuationPort valuationCache) {
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.fundamentalsRefreshService = fundamentalsRefreshService;
        this.adjFactorStore = adjFactorStore;
        this.consensusCache = consensusCache;
        this.marginCache = marginCache;
        this.valuationCache = valuationCache;
    }

    /** 见 {@link #cacheOnlyLocal}。 */
    void setCacheOnly(boolean v) { cacheOnlyLocal.set(v); }

    /** 单日窗口：computeWithData 需要的全部输入，一次取齐。 */
    record Window(
        WindowStats stats,                          // null = 该日无 K 线
        double[] close, double[] high, double[] low, double[] volume, long[] days,
        double rawClose,                            // NaN = 缺真实价，估值因子回退前复权
        List<FactorEngine.FundLine> funds,          // 已按 asOf 截断
        List<Snapshot> consensus,
        List<MarginRecord> margin,
        List<ValuationRecord> valuation
    ) {}

    /**
     * 取某股票在 asOf 时点的单日窗口。
     *
     * <p>K 线与财报失败向上抛（见类注释的失败语义）。顺序与拆分前一致：
     * K 线 → 财报 → 缓存刷新 → 数组转换/送转对齐 → 三路缓存 → 真实价。
     */
    Window loadWindow(StockIdentity stock, LocalDate asOf) {
        String code = stock.code();
        var bars = klineStore.query(code, Market.CN, KlinePeriod.DAILY,
            asOf.minusDays(LOOKBACK_CALENDAR_DAYS), asOf);
        var fundLines = finDataStore.queryHistory(code, asOf, 90, 16);
        // cacheOnly 契约：预计算/回测补算只用本地缓存，不发网络请求
        if (!cacheOnlyLocal.get()) fundamentalsRefreshService.ensureFresh(code);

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
            volArr = rescaleVolumeToSplit(code, volArr, dayArr, m, asOf);
            stats = scan(closeArr, highArr, lowArr, volArr, m);
        }
        // 一致预期 / 两融：单股路径直接读本地缓存（预计算路径由 computeBatch 批量预加载）
        var consensusSnaps = snapshotsOrEmpty(code, asOf);
        var marginRows = marginOrEmpty(code, asOf);
        var valuationRows = valuationOrEmpty(code, asOf);
        return new Window(stats, closeArr, highArr, lowArr, volArr, dayArr,
            rawCloseAt(code, asOf.minusDays(LOOKBACK_CALENDAR_DAYS), asOf),
            parseFundLines(fundLines), consensusSnaps, marginRows, valuationRows);
    }

    /** K 线查询（含回看窗口推导）——批量路径里"没有预取数据"时的唯一读库入口。 */
    List<KLineBar> queryBars(String code, LocalDate from, LocalDate to) {
        return klineStore.query(code, Market.CN, KlinePeriod.DAILY,
            from.minusDays(LOOKBACK_CALENDAR_DAYS), to);
    }

    /**
     * 批量：调用方已预取数据时（全市场预计算），本类不再读库。
     *
     * <p>这里只把"一次 IO"的部分做完（K 线原样持有 + 基本面解析 + 三路缓存 + 真实价窗口），
     * 逐日切片交给 {@link #windowAt}。逐日转换 BigDecimal→double 不做全量预转，
     * 是因为切片长度随日期变化（只用到截至当日的 n 根），预转得不到收益。
     *
     * @param bars    调用方预取的全量 K 线（null 时由本类按 from/to 查询；空列表由调用方判断）
     * @param funds   已解析的基本面行；<b>null 时由本类从 H2 加载并解析</b>（含并发配额）
     * @return 预取结果；<b>null 表示等待 H2 配额时线程被中断</b>，调用方应放弃本次批量计算
     */
    Range preloadRange(StockIdentity stock, LocalDate from, LocalDate to,
                       List<KLineBar> bars, List<FactorEngine.FundLine> funds,
                       List<Snapshot> consensus,
                       List<MarginRecord> margin,
                       List<ValuationRecord> valuation) {
        String code = stock.code();
        List<KLineBar> allBars = bars != null ? bars : queryBars(code, from, to);

        // 基本面：优先使用外部传入的预加载数据，避免并发查 H2
        List<FactorEngine.FundLine> parsedFunds = funds;
        if (parsedFunds == null) {
            List<String> raw;
            boolean acquired = false;
            try {
                H2_QUOTA.acquire();
                acquired = true;
                raw = finDataStore.queryHistory(code, to, 90, 32);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } finally {
                if (acquired) H2_QUOTA.release();
            }
            // 把基本面预解析为 FundLine 对象列表（每股票一次 JSON 解析，逐日二分截断复用）
            parsedFunds = parseFundLines(raw);
        }

        // 一致预期 / 两融：null 时从本地缓存加载（全市场预计算由调用方批量预加载传入）
        if (consensus == null) consensus = snapshotsOrEmpty(code, to);
        if (margin == null) margin = marginOrEmpty(code, to);
        if (valuation == null) valuation = valuationOrEmpty(code, to);

        // 真实价窗口（估值类因子用，与 adj 窗口同范围；缺失则逐日回退 adj）
        List<KLineBar> allRawBars = null;
        try {
            allRawBars = klineStore.queryRaw(code, Market.CN, KlinePeriod.DAILY,
                from.minusDays(LOOKBACK_CALENDAR_DAYS), to);
        } catch (Exception e) {
            LOG.debug("queryRaw failed for {}: {}", code, e.getMessage());
        }

        return new Range(code, allBars, allRawBars, parsedFunds, consensus, margin, valuation);
    }

    /** 批量取数结果：一次 IO 的产物，逐日由 {@link #windowAt} 切片。 */
    record Range(
        String code, List<KLineBar> bars, List<KLineBar> rawBars,
        List<FactorEngine.FundLine> funds,
        List<Snapshot> consensus,
        List<MarginRecord> margin,
        List<ValuationRecord> valuation
    ) {}

    /**
     * 把批量结果切到 asOf 当日：截至当日的 K 线数组 + 窗口统计 + 真实价 + 已截断的基本面。
     *
     * <p>无前视：bar 数用二分截断（{@link FactorMath#filterBarsUpToIndex}），
     * 基本面按披露日截断（{@link FactorMath#fundLinesUpTo}），真实价取"截至当日最后一根"。
     *
     * @return 该日窗口；截至 asOf 无 K 线时 {@code stats == null}，调用方跳过该日
     */
    Window windowAt(Range range, LocalDate asOf) {
        int n = filterBarsUpToIndex(range.bars(), asOf);
        if (n == 0) {
            return new Window(null, null, null, null, null, null, Double.NaN,
                List.of(), range.consensus(), range.margin(), range.valuation());
        }

        double[] closeArr = new double[n], highArr = new double[n], lowArr = new double[n];
        double[] volArr = new double[n];
        long[] dayArr = new long[n];
        for (int i = 0; i < n; i++) {
            var b = range.bars().get(i);
            closeArr[i] = b.close().doubleValue();
            highArr[i] = b.high().doubleValue();
            lowArr[i] = b.low().doubleValue();
            volArr[i] = b.volume();
            dayArr[i] = b.date().toEpochDay();
        }
        // 量能股本口径对齐（逐日拷贝后缩放，共享数组不动）
        volArr = rescaleVolumeToSplit(range.code(), volArr, dayArr, n, asOf);

        // 一次扫描窗口统计（全部 K 线因子共享，替代逐因子重复扫描）
        WindowStats stats = scan(closeArr, highArr, lowArr, volArr, n);

        // 当日真实收盘（估值用；缺失回退 adj）
        double rawClose = Double.NaN;
        var allRawBars = range.rawBars();
        if (allRawBars != null && !allRawBars.isEmpty()) {
            int rn = filterBarsUpToIndex(allRawBars, asOf);
            if (rn > 0) {
                double v = allRawBars.get(rn - 1).close().doubleValue();
                if (v > 0) rawClose = v;
            }
        }

        // 过滤到 d 日可用的基本面（考虑 90 天发布延迟，内存二分截断，无 JSON 解析）
        return new Window(stats, closeArr, highArr, lowArr, volArr, dayArr, rawClose,
            fundLinesUpTo(range.funds(), asOf, 90),
            range.consensus(), range.margin(), range.valuation());
    }

    /** 一致预期：缓存读取失败 → 空 List（降级事实写在返回值里）。 */
    private List<Snapshot> snapshotsOrEmpty(String code, LocalDate asOf) {
        try {
            return consensusCache.querySnapshots(code, asOf);
        } catch (Exception e) {
            LOG.debug("consensus cache failed for {}@{}: {}", code, asOf, e.getMessage());
            return List.of();
        }
    }

    /** 两融：缓存读取失败 → 空 List。 */
    private List<MarginRecord> marginOrEmpty(String code, LocalDate asOf) {
        try {
            return marginCache.query(code, asOf);
        } catch (Exception e) {
            LOG.debug("margin cache failed for {}@{}: {}", code, asOf, e.getMessage());
            return List.of();
        }
    }

    /** 估值历史：缓存读取失败 → 空 List（PE_PCTL 当日缺失）。 */
    private List<ValuationRecord> valuationOrEmpty(String code, LocalDate asOf) {
        try {
            return valuationCache.query(code, asOf);
        } catch (Exception e) {
            LOG.debug("valuation cache failed for {}@{}: {}", code, asOf, e.getMessage());
            return List.of();
        }
    }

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
        final java.util.List<FactorPoint> pts;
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
            var rawBars = klineStore.queryRaw(code, Market.CN, KlinePeriod.DAILY, from, asOf);
            if (rawBars == null || rawBars.isEmpty()) return Double.NaN;
            var last = rawBars.get(rawBars.size() - 1);
            if (last.date().isAfter(asOf)) return Double.NaN;
            double v = last.close().doubleValue();
            return v > 0 ? v : Double.NaN;
        } catch (Exception e) {
            return Double.NaN;
        }
    }

    /** 市场 120 日动量缓存: asOf → 基准收益（批次内确定，预计算冻结生效时一次性计算）。 */
    private final java.util.concurrent.ConcurrentHashMap<LocalDate, Double> benchmarkMomentumCache =
        new java.util.concurrent.ConcurrentHashMap<>();

    /** 基准指数截至 asOf 的 120 日收益（缓存 per 交易日；失败不缓存，下次重算）。 */
    double benchmarkMomentum(LocalDate asOf) {
        Double hit = benchmarkMomentumCache.get(asOf);
        if (hit != null) return hit;
        double v;
        try {
            var bars = klineStore.queryIndex(REL_MOMENTUM_BENCHMARK, Market.CN,
                KlinePeriod.DAILY, asOf.minusDays(400), asOf);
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

    /** 基准指数截至 asOf 的逐日收益（缓存 per 交易日；空表不缓存，缺数可随补采恢复）。 */
    Map<LocalDate, Double> benchmarkDailyReturns(LocalDate asOf) {
        var hit = benchReturnCache.get(asOf);
        if (hit != null) return hit;
        Map<LocalDate, Double> m;
        try {
            var bars = klineStore.queryIndex(REL_MOMENTUM_BENCHMARK, Market.CN,
                KlinePeriod.DAILY, asOf.minusDays(90), asOf);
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
}
