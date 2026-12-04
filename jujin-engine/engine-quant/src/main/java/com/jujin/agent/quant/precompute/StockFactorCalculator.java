package com.jujin.agent.quant.precompute;

import com.jujin.agent.market.index.StockCatalogPort;
import com.jujin.agent.quant.contract.UniverseFilter;
import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.factor.FactorEngine;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.MarginRecord;
import com.jujin.agent.storage.port.Snapshot;
import com.jujin.agent.storage.port.SnapshotRow;
import com.jujin.agent.storage.port.ValuationRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * 一只股票在一段交易日内的因子 + 每日快照 —— 预计算的计算单元。
 *
 * <p>从 {@link FactorPrecomputeService} 抽出。这里只做"给定代码算结果"，不碰队列、
 * 不碰进度、不碰并发调度；因此可以脱离整条流水线单独喂一组 K 线验证。
 * 可交易/流动性门槛也在本类：它们与快照行走的是同一份内存 bars，分开会白读一遍文件。
 */
final class StockFactorCalculator {

    private static final Logger LOG = LoggerFactory.getLogger(StockFactorCalculator.class);

    /** 一个股票在批次中的计算结果：因子行 + 每日快照行。 */
    record Result(List<FactorRow> factors, List<SnapshotRow> snapshots) {
        static Result empty() { return new Result(List.of(), List.of()); }
    }

    private final KlineReadPort klineStore;
    private final StockCatalogPort stockInfoIndex;
    private final FactorEngine factorEngine;

    StockFactorCalculator(KlineReadPort klineStore, StockCatalogPort stockInfoIndex,
                          FactorEngine factorEngine) {
        this.klineStore = klineStore;
        this.stockInfoIndex = stockInfoIndex;
        this.factorEngine = factorEngine;
    }

    /**
     * 单股票批量计算 — 一只股票在所有交易日范围内的因子 + 每日元信息。
     *
     * <p>流程：
     * <ol>
     *   <li>查 K 线覆盖范围，筛选实际可算的交易日</li>
     *   <li>调用 {@link FactorEngine#computeBatch} — 一次 IO 加载全量 K 线 + 基本面，
     *       然后在内存中逐日切片计算 40+ 因子强度</li>
     *   <li>对每个交易日判断 ST/可交易/流动性，生成元信息行</li>
     * </ol>
     *
     * <p>不触发网络请求（只读本地缓存），适合 VT 全量并发。
     */
    Result compute(String code, List<LocalDate> tradingDays,
                   List<String> preloadedFunds,
                   List<Snapshot> consensus,
                   List<MarginRecord> margin,
                   List<ValuationRecord> valuation) {
        var earliestOpt = klineStore.earliestDate(code, Market.CN, KlinePeriod.DAILY);
        var latestOpt = klineStore.latestDate(code, Market.CN, KlinePeriod.DAILY);
        if (earliestOpt.isEmpty() || latestOpt.isEmpty())
            return Result.empty();

        LocalDate stockFrom = earliestOpt.get();
        LocalDate stockTo = latestOpt.get();
        var identity = stockInfoIndex.getIdentity(code);
        if (identity == null) return Result.empty();

        // 筛选该股票的实际交易日
        var actualDays = new ArrayList<LocalDate>();
        for (LocalDate d : tradingDays) {
            if (!d.isBefore(stockFrom) && !d.isAfter(stockTo)) actualDays.add(d);
        }
        if (actualDays.isEmpty()) return Result.empty();

        // 一次加载该股票 K 线：回看 500 天（因子窗口上限 250 根×2 日历日）+ 覆盖全部实际交易日，
        // 避免加载文件全量历史（10 年 ≈ 2400 根 vs 回测窗口 ≈ 900 根）
        LocalDate loadFrom = actualDays.get(0).minusDays(500);
        if (loadFrom.isBefore(stockFrom)) loadFrom = stockFrom;
        List<KLineBar> allBars;
        try {
            allBars = klineStore.query(code, Market.CN, KlinePeriod.DAILY, loadFrom, stockTo);
        } catch (Exception e) {
            LOG.debug("Failed to load K-line for {}: {}", code, e.getMessage());
            return Result.empty();
        }
        if (allBars == null || allBars.isEmpty()) return Result.empty();

        // 批量计算因子（复用已加载 K 线，避免二次 IO；filterBarsUpTo 按日截断，无前视）
        var batchResults = factorEngine.computeBatch(identity, actualDays, preloadedFunds, allBars,
            consensus, margin, valuation);

        // 日期→K 线映射（同一份 K 线，快照行取 OHLCV/成交额，零二次 IO）
        var barByDate = new HashMap<LocalDate, KLineBar>(allBars.size());
        for (var b : allBars) {
            barByDate.put(b.date(), b);
        }

        String stockName = identity.name();
        boolean nameIsSt = UniverseFilter.defaultFilter().isStStock(stockName);

        var factorRows = new ArrayList<FactorRow>();
        var snapshotRows = new ArrayList<SnapshotRow>();

        for (LocalDate d : actualDays) {
            try {
                // ── 因子（已从批量结果取） ──
                var sf = batchResults.get(d);
                if (sf != null && sf.available() >= 3) {
                    var map = new HashMap<String, Double>();
                    for (Factor f : Factor.values()) {
                        if (sf.has(f)) map.put(f.name(), sf.get(f));
                    }
                    factorRows.add(new FactorRow(code, d, map, sf.available()));
                }

                // ── 每日快照（内存二分判断，不再重读 K 线文件） ──
                boolean tradeable = isTradeable(stockName, d, allBars);
                boolean liquid = isLiquid(d, allBars);
                var bar = barByDate.get(d);
                if (bar != null) {
                    snapshotRows.add(new SnapshotRow(code, d,
                        nameIsSt, tradeable, liquid,
                        bar.close().doubleValue(), bar.open().doubleValue(),
                        bar.high().doubleValue(), bar.low().doubleValue(),
                        bar.volume(),
                        bar.amount() != null ? bar.amount().doubleValue() : 0));
                }

            } catch (Exception e) {
                LOG.debug("computeStock {}@{}: {}", code, d, e.getMessage());
            }
        }
        return new Result(factorRows, snapshotRows);
    }

    // ═══════════════════════════════════════════════════════════════
    // 可交易 / 流动性门槛（复用同一条 bars，零二次 IO）
    // ═══════════════════════════════════════════════════════════════

    /** 是否可交易: 非ST 且 上市≥60天（近365日历日内 K 线 ≥60 根）。内存版，复用已加载 bars，零文件 IO。 */
    static boolean isTradeable(String name, LocalDate asOf, List<KLineBar> bars) {
        if (UniverseFilter.defaultFilter().isStStock(name)) return false;
        return countBarsInRange(bars, asOf.minusDays(365), asOf) >= 60;
    }

    /** 流动性门槛: 近20日均成交额 > 1000 万元（amt 单位为万元，阈值即 1000）。 */
    static boolean isLiquid(LocalDate asOf, List<KLineBar> bars) {
        int lo = lowerBound(bars, asOf.minusDays(40));
        int hi = upperBound(bars, asOf);
        int count = hi - lo;
        if (count < 20) return false;
        double sum = 0; int n = 0;
        for (int i = hi - 20; i < hi; i++) {
            BigDecimal amount = bars.get(i).amount();
            double a = amount != null ? amount.doubleValue() : 0;
            if (a > 0) { sum += a; n++; }
        }
        return n >= 10 && sum / n > 1_000;
    }

    /** bars（须按日期升序）中日期落在 [from, to] 内的数量。O(log n)。 */
    private static int countBarsInRange(List<KLineBar> bars, LocalDate from, LocalDate to) {
        return Math.max(0, upperBound(bars, to) - lowerBound(bars, from));
    }

    /** 第一个 date >= d 的索引（bars 须按日期升序）。 */
    private static int lowerBound(List<KLineBar> bars, LocalDate d) {
        int lo = 0, hi = bars.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (bars.get(mid).date().isBefore(d)) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** 第一个 date > d 的索引（bars 须按日期升序）。 */
    private static int upperBound(List<KLineBar> bars, LocalDate d) {
        int lo = 0, hi = bars.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (!bars.get(mid).date().isAfter(d)) lo = mid + 1; else hi = mid;
        }
        return lo;
    }
}
