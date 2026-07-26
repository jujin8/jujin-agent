package com.jujin.agent.backtest;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import com.jujin.agent.strategy.SectorHeatService;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;

/**
 * 默认市场数据实现 — 基于 {@link PrecomputedFactorStore} 预计算价格。
 *
 * <p>股价从 {@code stock_daily_meta} 的 {@code close_price/open_price} 列读取，
 * 避免回测时反复读 K 线文件。
 * KlineStore 保留作为回退（预计算无该日期数据时兜底）。
 */
public final class KlineMarketDataAccess implements MarketDataAccess {

    private static final Logger LOG = LoggerFactory.getLogger(KlineMarketDataAccess.class);

    private final KlineStore klineStore;               // 回退用
    private final StockInfoIndex stockInfoIndex;
    private final SectorHeatService sectorHeatService;
    private final PrecomputedFactorStore precomputedStore;

    // 回测生命周期缓存: date → snapshot
    private final Map<LocalDate, MarketSnapshot> snapshotCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** 预计算市场上下文缓存（preloadRange 预加载）。 */
    private final Map<LocalDate, PrecomputedFactorStore.MarketContextRow> ctxCache = new HashMap<>();

    @Inject
    public KlineMarketDataAccess(KlineStore klineStore, StockInfoIndex stockInfoIndex,
                                  SectorHeatService sectorHeatService,
                                  PrecomputedFactorStore precomputedStore) {
        this(klineStore, stockInfoIndex, sectorHeatService, "000905", precomputedStore);
    }

    public KlineMarketDataAccess(KlineStore klineStore, StockInfoIndex stockInfoIndex,
                                  SectorHeatService sectorHeatService,
                                  String benchmarkCode,
                                  PrecomputedFactorStore precomputedStore) {
        this.klineStore = klineStore;
        this.stockInfoIndex = stockInfoIndex;
        this.sectorHeatService = sectorHeatService;
        this.precomputedStore = precomputedStore;
    }

    /**
     * 回测启动前一次性加载一段日期范围的市场上下文到 {@link #ctxCache}。
     */
    public void preloadRange(LocalDate from, LocalDate to) {
        if (precomputedStore == null) return;
        var allCtx = precomputedStore.getAllMarketContexts(from, to);
        ctxCache.putAll(allCtx);
        LOG.info("Preloaded {} market contexts [{}, {}]", allCtx.size(), from, to);
    }

    @Override
    public MarketSnapshot snapshot(LocalDate date, Market market) {
        var cached = snapshotCache.get(date);
        if (cached != null) return cached;

        // 市场上下文（从预计算 store 或缓存查）
        PrecomputedFactorStore.MarketContextRow ctx;
        ctx = ctxCache.get(date);
        if (ctx == null) {
            if (precomputedStore == null) {
                throw new IllegalStateException(
                    "PrecomputedFactorStore 未配置。回测前必须先运行预计算。\n"
                    + "  请在 CLI 执行: fa precompute --from YYYY-MM-DD --to YYYY-MM-DD\n"
                    + "  或在代码中调用: FactorPrecomputeService.precomputeAll(from, to)");
            }
            ctx = precomputedStore.getMarketContext(date)
                .orElseThrow(() -> new IllegalStateException(
                    "缺少 " + date + " 的预计算市场上下文数据。\n"
                    + "  请运行: fa precompute --from YYYY-MM-DD --to YYYY-MM-DD"));
        }

        // 从预计算的 stock_daily_meta 一次性读取全市场当日价格
        var prices = new HashMap<String, Double>();
        var suspensions = new HashMap<String, Boolean>();
        if (precomputedStore != null) {
            var allPrices = precomputedStore.getAllPricesForDate(date);
            for (String code : stockInfoIndex.allCnCodes()) {
                var pr = allPrices.get(code);
                if (pr != null && pr.closePrice() > 0) {
                    prices.put(code, pr.closePrice());
                    suspensions.put(code, false);
                } else {
                    suspensions.put(code, true);
                }
            }
        }

        var snapshot = new MarketSnapshot(date, market, prices,
            ctx.sectorHeat(), suspensions, ctx.benchmarkChange(), 0.0,
            ctx.timingScore(), ctx.drawdown60d(), ctx.trendRegime(), this,
            sectorHeatService::getConceptTags);
        snapshotCache.put(date, snapshot);
        return snapshot;
    }

    @Override
    public OptionalDouble closingPrice(String code, Market market, LocalDate date) {
        // 主路径：从预计算 store 查
        if (precomputedStore != null) {
            var pr = precomputedStore.getPrice(code, date);
            if (pr.isPresent() && pr.get().closePrice() > 0)
                return OptionalDouble.of(pr.get().closePrice());
            // 非交易日回退：向前找最近 10 天
            for (int i = 1; i <= 10; i++) {
                pr = precomputedStore.getPrice(code, date.minusDays(i));
                if (pr.isPresent() && pr.get().closePrice() > 0)
                    return OptionalDouble.of(pr.get().closePrice());
            }
            return OptionalDouble.empty();
        }
        // 回退：从 K 线读（预计算未运行/未覆盖时）
        return closingPriceFallback(code, market, date);
    }

    @Override
    public OptionalDouble openPrice(String code, Market market, LocalDate date) {
        if (precomputedStore != null) {
            var pr = precomputedStore.getPrice(code, date);
            if (pr.isPresent() && pr.get().openPrice() > 0)
                return OptionalDouble.of(pr.get().openPrice());
            for (int i = 1; i <= 10; i++) {
                pr = precomputedStore.getPrice(code, date.minusDays(i));
                if (pr.isPresent() && pr.get().openPrice() > 0)
                    return OptionalDouble.of(pr.get().openPrice());
            }
            return OptionalDouble.empty();
        }
        return openPriceFallback(code, market, date);
    }

    @Override
    public OptionalDouble lastAvailablePrice(String code, Market market, LocalDate date, int maxLookback) {
        if (precomputedStore != null) {
            for (int i = 0; i <= maxLookback; i++) {
                var pr = precomputedStore.getPrice(code, date.minusDays(i));
                if (pr.isPresent() && pr.get().closePrice() > 0)
                    return OptionalDouble.of(pr.get().closePrice());
            }
            return OptionalDouble.empty();
        }
        return lastAvailablePriceFallback(code, market, date, maxLookback);
    }

    // ── K 线回退（预计算未覆盖时兜底） ─────────────────

    private OptionalDouble closingPriceFallback(String code, Market market, LocalDate date) {
        var bars = klineStore.query(code, market, KlineStore.Period.DAILY,
            date.minusDays(500), date.plusDays(10));
        if (bars == null) return OptionalDouble.empty();
        for (var b : bars) {
            if (b.date().equals(date)) {
                double p = b.close().doubleValue();
                if (p > 0) return OptionalDouble.of(p);
            }
        }
        for (int i = 1; i <= 10; i++) {
            LocalDate prev = date.minusDays(i);
            for (var b : bars) {
                if (b.date().equals(prev)) {
                    double p = b.close().doubleValue();
                    if (p > 0) return OptionalDouble.of(p);
                }
            }
        }
        return OptionalDouble.empty();
    }

    private OptionalDouble openPriceFallback(String code, Market market, LocalDate date) {
        var bars = klineStore.query(code, market, KlineStore.Period.DAILY,
            date.minusDays(100), date.plusDays(10));
        if (bars != null) {
            for (var b : bars) {
                if (b.date().equals(date)) {
                    double p = b.open().doubleValue();
                    if (p > 0) return OptionalDouble.of(p);
                }
            }
            for (int i = 1; i <= 10; i++) {
                LocalDate prev = date.minusDays(i);
                for (var b : bars) {
                    if (b.date().equals(prev)) {
                        double p = b.open().doubleValue();
                        if (p > 0) return OptionalDouble.of(p);
                    }
                }
            }
        }
        return OptionalDouble.empty();
    }

    private OptionalDouble lastAvailablePriceFallback(String code, Market market, LocalDate date, int maxLookback) {
        for (int i = 0; i <= maxLookback; i++) {
            var opt = closingPriceFallback(code, market, date.minusDays(i));
            if (opt.isPresent()) return opt;
        }
        return OptionalDouble.empty();
    }
}
