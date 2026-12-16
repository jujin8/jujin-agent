package com.jujin.agent.quant.factor;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.indicators.IndicatorCalc;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.TechRow;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.FactorStorePort;
import com.jujin.agent.storage.port.FactorWriteSessionPort;

/**
 * 预处理 Step 2：技术指标。
 *
 * <p>MACD(12,26)、RSI(14)、Bollinger(20,2)
 * 从已缓存的 K 线算出后写入 {@link FactorStorePort}（与策略因子同表，
 * 通过方言无关 upsert 叠加）。由 {@link FactorPrecomputeService#precomputeAll}
 * 在 Step 1（策略因子）完成后自动触发。
 *
 * <p>独立计算保证：策略因子权重校准不影响技术指标；
 * 反之重算技术指标不碰策略因子。但二者都属于<b>预处理</b>阶段，
 * 回测时都只能从预处理结果读，不从 K 线文件直接算。
 *
 * <h3>计算内容</h3>
 * <ul>
 *   <li>MACD_DIF(12,26) — 手算 EMA，DIF/Price [-3%,+3%] → 0-100</li>
 *   <li>RSI(14) — 原生 0-100</li>
 *   <li>BOLL_PCT_B / BOLL_WIDTH(20,2) — 同上</li>
 * </ul>
 */
public final class TechPrecomputeService {

    private static final Logger LOG = LoggerFactory.getLogger(TechPrecomputeService.class);

    /** 队列哨兵：通知 writer 线程收尾（唯一实例，用 == 比较，避免与空结果混淆）。 */
    private static final List<TechRow> POISON = new ArrayList<>(0);

    /** writer 单批次行数。 */
    private static final int WRITE_BATCH_SIZE = 5000;

    /** MACD(12,26) 需要 26 根，ROADMAP 需要 250 根。取最大值 250。 */
    private static final int MAX_REQUIRED_BARS = 250;
    private static final int LOOKBACK_DAYS = MAX_REQUIRED_BARS * 2;

    private final KlineReadPort klineStore;
    private final StockCatalogPort stockInfoIndex;
    private final FactorStorePort store;

    @Inject
    public TechPrecomputeService(KlineReadPort klineStore, StockCatalogPort stockInfoIndex,
                                  FactorStorePort store) {
        this.klineStore = klineStore;
        this.stockInfoIndex = stockInfoIndex;
        this.store = store;
    }

    // ── 防重入 ──
    /** CAS 认领（与策略因子侧同款缺陷修复）。 */
    private final java.util.concurrent.atomic.AtomicBoolean running =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    public boolean isRunning() { return running.get(); }

    // ═══════════════════════════════════════════════════════════════
    // 全市场入口
    // ═══════════════════════════════════════════════════════════════

    /**
     * 全市场技术指标预计算 — 只算指定日期范围。
     *
     * <p>防重入：自身 {@code running} 标志防止并发调用。
     *
     * <p>每只股票一个虚拟线程并发加载 K 线、计算指标、产出 FactorRow，
     * 结果通过 {@link FactorStorePort#upsertFactorsBatch} 批量写入。
     */
    public void precomputeAll(LocalDate from, LocalDate to) {
        precomputeAll(from, to, FactorWriteSessionPort.INLINE_SESSION);
    }

    /** 带写入会话的重载：writer 线程经 {@code session.runScoped} 写 staging ingest。 */
    public void precomputeAll(LocalDate from, LocalDate to,
                              FactorWriteSessionPort.Session session) {
        var writeSession = session == null ? FactorWriteSessionPort.INLINE_SESSION : session;
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("技术指标预计算正在运行中，请等待完成后再试");
        }
        var counter = new java.util.concurrent.atomic.AtomicInteger(0);
        var writerCount = new java.util.concurrent.atomic.AtomicLong(0);
        // 边算边写：有界队列 + 单 writer 批量落盘，避免全量结果驻留内存（与策略因子同款模式）
        var queue = new LinkedBlockingQueue<List<TechRow>>(32);
        // 写者硬化（照抄策略因子侧的既有教训）：upsert 抛错必须记录并退出循环，
        // 否则写者死亡 → 队列满 → 生产者永久阻塞在 put → join 永不返回、
        // running 永真。旧实现只捕 InterruptedException，是已知缺陷的孪生遗漏。
        var writerError = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread writer = null;
        boolean finished = false;
        try {
            var allCodes = stockInfoIndex.allCnCodes();
            var tradingDays = collectTradingDays(from, to);
            LOG.info("TechPrecomputeService: precomputing for {} stocks, {} trading days [{}, {}]...",
                allCodes.size(), tradingDays.size(), from, to);
            PrecomputeGlobals.step("tech").total = allCodes.size();
            PrecomputeGlobals.step("tech").done = 0;
            PrecomputeGlobals.step("tech").running = true;

            writer = Thread.ofPlatform().name("tech-writer").daemon(true).start(() -> {
                var batch = new ArrayList<TechRow>();
                try {
                    while (writerError.get() == null) {
                        var rows = queue.take();
                        if (rows == POISON) break;
                        batch.addAll(rows);
                        if (batch.size() >= WRITE_BATCH_SIZE) {
                            try {
                                writeSession.runScoped(() -> store.upsertTechBatch(batch));
                                writerCount.addAndGet(batch.size());
                            } catch (Throwable t) {
                                writerError.set(t);
                                return;
                            }
                            batch.clear();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    if (!batch.isEmpty() && writerError.get() == null) {
                        try {
                            writeSession.runScoped(() -> store.upsertTechBatch(batch));
                            writerCount.addAndGet(batch.size());
                        } catch (Throwable t) {
                            writerError.compareAndSet(null, t);
                        }
                    }
                }
            });

            try (var executor = Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual().name("tech-", 0).factory())) {
                var futures = new ArrayList<CompletableFuture<Void>>(allCodes.size());
                for (String code : allCodes) {
                    String c = code;
                    futures.add(CompletableFuture.runAsync(() -> {
                        if (writerError.get() != null) return; // 写者已死，快速让路
                        var rows = computeStock(c, tradingDays);
                        try {
                            // 队列满时背压（writer 慢则计算端阻塞，内存不会堆积）——与策略因子侧
                            // (FactorPrecomputeService) 同款语义：只有 writer 真死（writerError
                            // 已置位）才放弃本股结果。旧实现单次 offer 只等 60s 就判定 writer
                            // 死亡并中止整批，而 H2 MERGE 的 UPDATE 路径（表内已有大量行时）
                            // 单批耗时即可数分钟——误把"慢"当"死"，批次永远跑不完。
                            while (!queue.offer(rows, 2, java.util.concurrent.TimeUnit.SECONDS)) {
                                if (writerError.get() != null) return;
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        int done = counter.incrementAndGet();
                        if (done % 200 == 0 || done == allCodes.size()) {
                            PrecomputeGlobals.step("tech").done = done;
                            LOG.info("  tech progress: {}/{} ({}%)", done, allCodes.size(),
                                done * 100 / allCodes.size());
                        }
                    }, executor).exceptionally(ex -> {
                        LOG.warn("Tech precompute failed for {}: {}", c, ex.getMessage());
                        return null;
                    }));
                }
                for (var f : futures) f.join();
            }

            // 全部计算完成 → 通知 writer 收尾并等待落盘完成（不允许 writer 仍存活时返回成功）
            boolean interrupted = false;
            try {
                while (writerError.get() == null) {
                    if (queue.offer(POISON, 2, java.util.concurrent.TimeUnit.SECONDS)) break;
                }
            } catch (InterruptedException e) {
                interrupted = true;
                writerError.compareAndSet(null, e);
                writer.interrupt();
            }
            while (writer.isAlive()) {
                try {
                    writer.join();
                } catch (InterruptedException e) {
                    interrupted = true;
                    writerError.compareAndSet(null, e);
                    writer.interrupt();
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
            if (writerError.get() != null) {
                throw new IllegalStateException("技术指标落盘失败，批次中止", writerError.get());
            }
            finished = true;
            LOG.info("TechPrecomputeService done: {} rows (streaming)", writerCount.get());
        } finally {
            if (!finished && writer != null) {
                writerError.compareAndSet(null, new IllegalStateException("tech precompute aborted"));
                queue.clear();
                writer.interrupt();
                boolean interrupted = false;
                while (writer.isAlive()) {
                    try {
                        writer.join();
                    } catch (InterruptedException e) {
                        interrupted = true;
                        writer.interrupt();
                    }
                }
                if (interrupted) Thread.currentThread().interrupt();
            }
            PrecomputeGlobals.step("tech").running = false;
            running.set(false);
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
     * <p>返回的 {@link TechRow} 只包含技术指标因子。
     */
    List<TechRow> computeStock(String code,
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
        var rsi14 = rsiSeries(prices, 14);

        // ── Bollinger 按日期查表（预算一次）──
        var bollPctB = new HashMap<LocalDate, Double>();
        var bollWidth = new HashMap<LocalDate, Double>();
        if (n >= 20) precomputeBollinger(allBars, bollPctB, bollWidth);

        // ── 逐日查表 ──
        var rows = new ArrayList<TechRow>();
        for (LocalDate d : actualDays) {
            try {
                Integer idx = dateIndex.get(d);
                if (idx == null) continue;
                var map = new HashMap<String, Double>();

                if (idx >= 25) { // 26+ bars
                    double dif = ema12[idx] - ema26[idx];
                    if (prices[idx] > 0) {
                        // 带宽 ±10%（原 ±3% 实测 30-50% 饱和，A 股 DIF/Price 分布更宽）
                        map.put(Factor.MACD_DIF.name(), FactorMath.clamp((dif / prices[idx] + 0.10) / 0.20 * 100));
                    }
                }
                if (idx >= 14) { // 15+ bars
                    map.put(Factor.RSI.name(), rsi14[idx]);
                }
                if (bollPctB.containsKey(d)) map.put(Factor.BOLL_PCT_B.name(), bollPctB.get(d));
                if (bollWidth.containsKey(d)) map.put(Factor.BOLL_WIDTH.name(), bollWidth.get(d));

                if (!map.isEmpty()) rows.add(new TechRow(
                    code, d, serializeTechMap(map)));
            } catch (Exception e) {
                LOG.debug("tech compute {}@{}: {}", code, d, e.getMessage());
            }
        }

        if (n < MAX_REQUIRED_BARS) {
            var missing = new ArrayList<String>();
            if (n < 26)  missing.add("MACD_DIF(需26)");
            if (n < 20)  missing.add("BOLL(需20)");
            if (n < 15)  missing.add("RSI(需15)");
            LOG.warn("{}: 仅{}根K线，以下技术指标无法计算: {}", code, n, String.join(", ", missing));
        }
        return rows;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════════

    private List<LocalDate> filterActualDays(String code, List<LocalDate> tradingDays) {
        var earliest = klineStore.earliestDate(code, Market.CN, KlinePeriod.DAILY);
        var latest = klineStore.latestDate(code, Market.CN, KlinePeriod.DAILY);
        if (earliest.isEmpty() || latest.isEmpty()) return List.of();
        var result = new ArrayList<LocalDate>();
        for (LocalDate d : tradingDays) {
            if (!d.isBefore(earliest.get()) && !d.isAfter(latest.get())) result.add(d);
        }
        return result;
    }

    private List<KLineBar> loadBars(String code, List<LocalDate> actualDays) {
        try {
            return klineStore.query(code, Market.CN, KlinePeriod.DAILY,
                actualDays.get(0).minusDays(LOOKBACK_DAYS),
                actualDays.get(actualDays.size() - 1));
        } catch (Exception e) {
            LOG.debug("Failed to load K-line for {}: {}", code, e.getMessage());
            return null;
        }
    }

    /** 从全量 K 线一次预算 Bollinger，按日期填入两张 Map。 */
    private static void precomputeBollinger(List<KLineBar> allBars,
                                            Map<LocalDate, Double> bollPctB,
                                            Map<LocalDate, Double> bollWidth) {
        var closes = new ArrayList<BigDecimal>(allBars.size());
        for (var b : allBars) {
            closes.add(b.close());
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
                bollPctB.put(d, FactorMath.clamp((close - lower) / (upper - lower) * 100));
                if (middle > 0) bollWidth.put(d, FactorMath.clamp((upper - lower) / middle * 100));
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



    private static List<LocalDate> collectTradingDays(LocalDate from, LocalDate to) {
        var days = new ArrayList<LocalDate>();
        LocalDate d = from;
        while (!d.isAfter(to)) {
            if (com.jujin.agent.config.TradingCalendar.isTradingDay(d, Market.CN)) {
                days.add(d);
            }
            d = d.plusDays(1);
        }
        return days;
    }

    /** 技术指标行 → JSON（与因子行同一序列化约定：按 key 升序，便于比对与缓存）。 */
    private static String serializeTechMap(java.util.Map<String, Double> m) {
        var sb = new StringBuilder("{");
        boolean first = true;
        for (var e : new java.util.TreeMap<>(m).entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(e.getKey()).append("\":").append(e.getValue());
        }
        return sb.append('}').toString();
    }
}
