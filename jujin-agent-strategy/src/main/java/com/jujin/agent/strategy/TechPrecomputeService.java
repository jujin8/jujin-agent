package com.jujin.agent.strategy;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.indicator.IndicatorCalc;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;

/**
 * 预处理 Step 2：技术指标。
 *
 * <p>MACD(12,26)、MACD(12,200)、RSI(14)、KDJ(9,3,3)、Bollinger(20,2)
 * 从已缓存的 K 线算出后写入 {@link PrecomputedFactorStore}（与策略因子同表，
 * 通过 MERGE INTO 叠加）。由 {@link FactorPrecomputeService#precomputeAll}
 * 在 Step 1（策略因子）完成后自动触发。
 *
 * <p>独立计算保证：策略因子权重校准不影响技术指标；
 * 反之重算技术指标不碰策略因子。但二者都属于<b>预处理</b>阶段，
 * 回测时都只能从预处理结果读，不从 K 线文件直接算。
 *
 * <h3>计算内容</h3>
 * <ul>
 *   <li>MACD_DIF(12,26) — 手算 EMA，DIF/Price [-3%,+3%] → 0-100</li>
 *   <li>MACD200_DIF(12,200) — 同上，需 200+ 根 K 线</li>
 *   <li>RSI(14) — 原生 0-100</li>
 *   <li>KDJ_K / KDJ_D(9,3,3) — 基于 {@link IndicatorCalc}，预算一次按日期查表</li>
 *   <li>BOLL_PCT_B / BOLL_WIDTH(20,2) — 同上</li>
 * </ul>
 */
public final class TechPrecomputeService {

    private static final Logger LOG = LoggerFactory.getLogger(TechPrecomputeService.class);

    /** 队列哨兵：通知 writer 线程收尾（唯一实例，用 == 比较，避免与空结果混淆）。 */
    private static final List<PrecomputedFactorStore.TechRow> POISON = new ArrayList<>(0);

    /** writer 单批次行数。 */
    private static final int WRITE_BATCH_SIZE = 5000;

    /** MACD(12,26) 需要 26 根，ROADMAP 需要 250 根。取最大值 250。 */
    private static final int MAX_REQUIRED_BARS = 250;
    private static final int LOOKBACK_DAYS = MAX_REQUIRED_BARS * 2;

    private final KlineStore klineStore;
    private final StockInfoIndex stockInfoIndex;
    private final PrecomputedFactorStore store;

    @Inject
    public TechPrecomputeService(KlineStore klineStore, StockInfoIndex stockInfoIndex,
                                  PrecomputedFactorStore store) {
        this.klineStore = klineStore;
        this.stockInfoIndex = stockInfoIndex;
        this.store = store;
    }

    // ── 防重入 ──
    private volatile boolean running = false;

    public boolean isRunning() { return running; }

    // ═══════════════════════════════════════════════════════════════
    // 全市场入口
    // ═══════════════════════════════════════════════════════════════

    /**
     * 全市场技术指标预计算 — 只算指定日期范围。
     *
     * <p>防重入：自身 {@code running} 标志防止并发调用。
     *
     * <p>每只股票一个虚拟线程并发加载 K 线、计算指标、产出 FactorRow，
     * 结果通过 {@link PrecomputedFactorStore#upsertFactorsBatch} 批量写入。
     */
    public void precomputeAll(LocalDate from, LocalDate to) {
        if (running) {
            throw new IllegalStateException("技术指标预计算正在运行中，请等待完成后再试");
        }
        running = true;
        try {
            var allCodes = stockInfoIndex.allCnCodes();
            var tradingDays = collectTradingDays(from, to);
            LOG.info("TechPrecomputeService: precomputing for {} stocks, {} trading days [{}, {}]...",
                allCodes.size(), tradingDays.size(), from, to);
            PrecomputeGlobals.step("tech").total = allCodes.size();
            PrecomputeGlobals.step("tech").done = 0;
            PrecomputeGlobals.step("tech").running = true;

        var counter = new java.util.concurrent.atomic.AtomicInteger(0);
        var writerCount = new java.util.concurrent.atomic.AtomicLong(0);

        // 边算边写：有界队列 + 单 writer 批量落盘，避免全量结果驻留内存（与策略因子同款模式）
        var queue = new LinkedBlockingQueue<List<PrecomputedFactorStore.TechRow>>(32);
        var writer = Thread.ofPlatform().name("tech-writer").daemon(true).start(() -> {
            var batch = new ArrayList<PrecomputedFactorStore.TechRow>();
            try {
                while (true) {
                    var rows = queue.take();
                    if (rows == POISON) break;
                    batch.addAll(rows);
                    if (batch.size() >= WRITE_BATCH_SIZE) {
                        store.upsertTechBatch(batch);
                        writerCount.addAndGet(batch.size());
                        batch.clear();
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                if (!batch.isEmpty()) {
                    store.upsertTechBatch(batch);
                    writerCount.addAndGet(batch.size());
                }
            }
        });

        try (var executor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("tech-", 0).factory())) {
            var futures = new ArrayList<CompletableFuture<Void>>(allCodes.size());
            for (String code : allCodes) {
                String c = code;
                futures.add(CompletableFuture.runAsync(() -> {
                    var rows = computeStock(c, tradingDays);
                    try {
                        queue.put(rows);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    int done = counter.incrementAndGet();
                    if (done % 200 == 0 || done == allCodes.size()) {
                        PrecomputeGlobals.step("tech").done = done;
                        LOG.info("  tech progress: {}/{} ({}%)", done, allCodes.size(), done * 100 / allCodes.size());
                    }
                }, executor).exceptionally(ex -> {
                    LOG.warn("Tech precompute failed for {}: {}", c, ex.getMessage());
                    return null;
                }));
            }
            for (var f : futures) f.join();
        }

        // 全部计算完成 → 通知 writer 收尾并等待落盘完成
        try {
            queue.put(POISON);
            writer.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        LOG.info("TechPrecomputeService done: {} rows (streaming)", writerCount.get());
        } finally {
            PrecomputeGlobals.step("tech").running = false;
            running = false;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 单股票
    // ═══════════════════════════════════════════════════════════════

    /**
     * 计算一只股票所有交易日的技术指标。
     *
     * <p>使用滑动缓存：一次加载全量 K 线，预算全量 EMA/RSI/KDJ/Bollinger 序列，
     * 逐日查表 O(1)。避免每天从头算 O(n²)。
     *
     * <p>返回的 {@link PrecomputedFactorStore.TechRow} 只包含技术指标因子。
     */
    List<PrecomputedFactorStore.TechRow> computeStock(String code,
                                                         List<LocalDate> tradingDays) {
        var actualDays = filterActualDays(code, tradingDays);
        if (actualDays.isEmpty()) return List.of();

        var allBars = loadBars(code, actualDays);
        if (allBars == null) return List.of();
        int n = allBars.size();

        // ── 日期→索引 映射（O(1) 查表替代 filterBarsUpTo 的 O(n) 扫描）──
        var dateIndex = new HashMap<LocalDate, Integer>(n);
        for (int i = 0; i < n; i++) dateIndex.put(allBars.get(i).date(), i);

        // ── 一次预算全量 MACD/RSI 序列 ──
        double[] prices = new double[n];
        for (int i = 0; i < n; i++) prices[i] = allBars.get(i).close().doubleValue();
        var ema12 = emaSeries(prices, 12);
        var ema26 = emaSeries(prices, 26);
        var ema200 = emaSeries(prices, 200);
        var rsi14 = rsiSeries(prices, 14);

        // ── KDJ + Bollinger 按日期查表（预算一次）──
        var kdjK = new HashMap<LocalDate, Double>();
        var kdjD = new HashMap<LocalDate, Double>();
        var bollPctB = new HashMap<LocalDate, Double>();
        var bollWidth = new HashMap<LocalDate, Double>();
        if (n >= 9) precomputeKdjBoll(allBars, kdjK, kdjD, bollPctB, bollWidth);

        // ── 逐日查表 ──
        var rows = new ArrayList<PrecomputedFactorStore.TechRow>();
        for (LocalDate d : actualDays) {
            try {
                Integer idx = dateIndex.get(d);
                if (idx == null) continue;
                var map = new HashMap<String, Double>();

                if (idx >= 25) { // 26+ bars
                    double dif = ema12[idx] - ema26[idx];
                    if (prices[idx] > 0) {
                        map.put(Factor.MACD_DIF.name(), clamp((dif / prices[idx] + 0.03) / 0.06 * 100));
                    }
                }
                if (idx >= 199) { // 200+ bars
                    double dif = ema12[idx] - ema200[idx];
                    if (prices[idx] > 0) {
                        map.put(Factor.MACD200_DIF.name(), clamp((dif / prices[idx] + 0.03) / 0.06 * 100));
                    }
                }
                if (idx >= 14) { // 15+ bars
                    map.put(Factor.RSI.name(), rsi14[idx]);
                }
                if (kdjK.containsKey(d)) map.put(Factor.KDJ_K.name(), kdjK.get(d));
                if (kdjD.containsKey(d)) map.put(Factor.KDJ_D.name(), kdjD.get(d));
                if (bollPctB.containsKey(d)) map.put(Factor.BOLL_PCT_B.name(), bollPctB.get(d));
                if (bollWidth.containsKey(d)) map.put(Factor.BOLL_WIDTH.name(), bollWidth.get(d));

                if (!map.isEmpty()) rows.add(new PrecomputedFactorStore.TechRow(
                    code, d, PrecomputedFactorStore.serializeFactorMap(map)));
            } catch (Exception e) {
                LOG.debug("tech compute {}@{}: {}", code, d, e.getMessage());
            }
        }

        if (n < MAX_REQUIRED_BARS) {
            var missing = new ArrayList<String>();
            if (n < 200) missing.add("MACD200_DIF(需200)");
            if (n < 26)  missing.add("MACD_DIF(需26)");
            if (n < 20)  missing.add("BOLL(需20)");
            if (n < 15)  missing.add("RSI(需15)");
            if (n < 9)   missing.add("KDJ(需9)");
            LOG.warn("{}: 仅{}根K线，以下技术指标无法计算: {}", code, n, String.join(", ", missing));
        }
        return rows;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════════

    private List<LocalDate> filterActualDays(String code, List<LocalDate> tradingDays) {
        var earliest = klineStore.earliestDate(code, Market.CN, KlineStore.Period.DAILY);
        var latest = klineStore.latestDate(code, Market.CN, KlineStore.Period.DAILY);
        if (earliest.isEmpty() || latest.isEmpty()) return List.of();
        var result = new ArrayList<LocalDate>();
        for (LocalDate d : tradingDays) {
            if (!d.isBefore(earliest.get()) && !d.isAfter(latest.get())) result.add(d);
        }
        return result;
    }

    private List<KLineBar> loadBars(String code, List<LocalDate> actualDays) {
        try {
            return klineStore.query(code, Market.CN, KlineStore.Period.DAILY,
                actualDays.get(0).minusDays(LOOKBACK_DAYS),
                actualDays.get(actualDays.size() - 1));
        } catch (Exception e) {
            LOG.debug("Failed to load K-line for {}: {}", code, e.getMessage());
            return null;
        }
    }

    /** 从全量 K 线一次预算 KDJ + Bollinger，按日期填入四张 Map。 */
    private static void precomputeKdjBoll(List<KLineBar> allBars,
                                           Map<LocalDate, Double> kdjK,
                                           Map<LocalDate, Double> kdjD,
                                           Map<LocalDate, Double> bollPctB,
                                           Map<LocalDate, Double> bollWidth) {
        var closes = new ArrayList<BigDecimal>(allBars.size());
        var highs = new ArrayList<BigDecimal>(allBars.size());
        var lows = new ArrayList<BigDecimal>(allBars.size());
        for (var b : allBars) {
            closes.add(b.close());
            highs.add(b.high());
            lows.add(b.low());
        }

        // KDJ
        var kdjPts = IndicatorCalc.kdj(highs, lows, closes);
        for (int i = 0; i < allBars.size() && i < kdjPts.size(); i++) {
            var p = kdjPts.get(i);
            if (p.k() != null) {
                var d = allBars.get(i).date();
                kdjK.put(d, clamp(p.k().doubleValue()));
                kdjD.put(d, clamp(p.d().doubleValue()));
            }
        }

        // Bollinger
        if (allBars.size() >= 20) {
            var bollPts = IndicatorCalc.bollinger(closes);
            for (int i = 0; i < allBars.size() && i < bollPts.size(); i++) {
                var p = bollPts.get(i);
                if (p.upper() == null || p.lower() == null
                    || p.upper().doubleValue() <= p.lower().doubleValue()) continue;
                var d = allBars.get(i).date();
                double close = allBars.get(i).close().doubleValue();
                double upper = p.upper().doubleValue();
                double lower = p.lower().doubleValue();
                double middle = p.middle().doubleValue();
                bollPctB.put(d, clamp((close - lower) / (upper - lower) * 100));
                if (middle > 0) bollWidth.put(d, clamp((upper - lower) / middle * 100));
            }
        }
    }

    // ── 滑动序列预算（EMA / RSI）──

    /** EMA 全量序列。result[i] = EMA(period) 在 prices[i] 处的值。O(n)。 */
    private static double[] emaSeries(double[] prices, int period) {
        double k = 2.0 / (period + 1);
        double[] result = new double[prices.length];
        if (prices.length == 0) return result;
        // SMA 初始化
        double sum = 0;
        int limit = Math.min(period, prices.length);
        for (int i = 0; i < limit; i++) {
            sum += prices[i];
            result[i] = sum / (i + 1);
        }
        if (prices.length <= period) return result;
        result[period - 1] = sum / period;
        // 滑动递推
        for (int i = period; i < prices.length; i++) {
            result[i] = prices[i] * k + result[i - 1] * (1 - k);
        }
        return result;
    }

    /**
     * RSI(14) 全量序列（Wilder 平滑法）。result[i] = RSI 在 prices[i] 处的值。
     * O(n) 滑动递推，首 period+1 个值为 50。
     */
    private static double[] rsiSeries(double[] prices, int period) {
        double[] result = new double[prices.length];
        if (prices.length < period + 2) {
            Arrays.fill(result, 50);
            return result;
        }
        // 首段 SMA
        double avgGain = 0, avgLoss = 0;
        for (int i = 1; i <= period; i++) {
            double ch = prices[i] - prices[i - 1];
            if (ch > 0) avgGain += ch; else avgLoss -= ch;
        }
        avgGain /= period; avgLoss /= period;
        result[period] = avgLoss == 0 ? (avgGain > 0 ? 100 : 50)
            : 100.0 - 100.0 / (1 + avgGain / avgLoss);

        // 滑动递推
        for (int i = period + 1; i < prices.length; i++) {
            double ch = prices[i] - prices[i - 1];
            double gain = ch > 0 ? ch : 0;
            double loss = ch < 0 ? -ch : 0;
            avgGain = (avgGain * (period - 1) + gain) / period;
            avgLoss = (avgLoss * (period - 1) + loss) / period;
            result[i] = avgLoss == 0 ? (avgGain > 0 ? 100 : 50)
                : 100.0 - 100.0 / (1 + avgGain / avgLoss);
        }
        // 首 period+1 个元素设为中性
        for (int i = 0; i <= period && i < prices.length; i++) result[i] = 50;
        return result;
    }

    private static double clamp(double v) {
        return Math.max(0, Math.min(100, v));
    }

    private static List<LocalDate> collectTradingDays(LocalDate from, LocalDate to) {
        var days = new ArrayList<LocalDate>();
        LocalDate d = from;
        while (!d.isAfter(to)) {
            if (com.jujin.agent.data.TradingCalendar.isTradingDay(d, Market.CN)) {
                days.add(d);
            }
            d = d.plusDays(1);
        }
        return days;
    }
}
