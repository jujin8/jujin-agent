package com.jujin.agent.backtest;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.TradingCalendar;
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
    private final PrecomputedFactorStore precomputedStore;

    // 回测生命周期缓存: date → snapshot
    private final Map<LocalDate, MarketSnapshot> snapshotCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** 预计算市场上下文缓存（preloadRange 预加载）。 */
    private final Map<LocalDate, PrecomputedFactorStore.MarketContextRow> ctxCache = new HashMap<>();

    @Inject
    public KlineMarketDataAccess(KlineStore klineStore, PrecomputedFactorStore precomputedStore) {
        this.klineStore = klineStore;
        this.precomputedStore = precomputedStore;
    }

    /**
     * 回测启动前一次性加载一段日期范围的市场上下文到 {@link #ctxCache}。
     */
    public void preloadRange(LocalDate from, LocalDate to) {
        if (precomputedStore == null) return;
        var allCtx = precomputedStore.getAllMarketContexts(from, to);
        ctxCache.putAll(allCtx);

        // 补算缺失日期的 MarketContext（仅交易日 — 历史缺陷：周末行被回写污染 H2）
        var d = from;
        int filled = 0;
        while (!d.isAfter(to)) {
            if (TradingCalendar.isTradingDay(d, Market.CN) && !ctxCache.containsKey(d)) {
                var ctx = computeCtx(d);
                if (ctx != null) {
                    ctxCache.put(d, ctx);
                    try { precomputedStore.upsertMarketContext(ctx); filled++; }
                    catch (Exception ignored) {}
                }
            }
            d = d.plusDays(1);
        }
        if (filled > 0) LOG.info("实时补算 MarketContext {} 天, 已回写 H2", filled);
        LOG.info("Preloaded {} market contexts [{}, {}]", ctxCache.size(), from, to);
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
            // 只遍历有价格数据的股票，其余未出现的一律视为停牌（isSuspended 默认返回 false，
            // 但 PortfolioManager 中先查 price，price=0 时不会执行操作）
            for (var entry : allPrices.entrySet()) {
                String code = entry.getKey();
                var pr = entry.getValue();
                if (pr.closePrice() > 0) {
                    prices.put(code, pr.closePrice());
                } else {
                    suspensions.put(code, true);
                }
            }
        }

        var snapshot = new MarketSnapshot(date, market, prices,
            ctx.sectorHeat(), suspensions, ctx.benchmarkChange(), 0.0,
            ctx.timingScore(), ctx.drawdown60d(), ctx.trendRegime(), this);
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

    @Override
    public OptionalDouble volume(String code, Market market, LocalDate date) {
        try {
            var bars = klineStore.query(code, market, KlineStore.Period.DAILY, date.minusDays(10), date);
            if (bars != null) {
                for (var b : bars) {
                    if (b.date().equals(date))
                        return OptionalDouble.of(b.volume());  // 当日有记录: 真实成交量(可能为 0)
                }
                // 窗口内有数据但当日无记录 → 停牌无成交
                if (!bars.isEmpty()) return OptionalDouble.of(0);
            }
        } catch (Exception e) {
            LOG.debug("volume query failed {} @{}: {}", code, date, e.getMessage());
        }
        return OptionalDouble.empty();  // 无任何数据 → 不设闸门（放行）
    }

    @Override
    public List<com.jujin.agent.data.KLineBar> historyBars(String code, Market market,
                                                           LocalDate from, LocalDate to) {
        var bars = klineStore.query(code, market, KlineStore.Period.DAILY, from, to);
        return bars != null ? bars : List.of();
    }

    /** 真实日内最高价（K 线）— 默认实现用 max(open,close) 近似，滑点区间检查会误拒高开低走日。 */
    @Override
    public OptionalDouble highPrice(String code, Market market, LocalDate date) {
        try {
            var bars = klineStore.query(code, market, KlineStore.Period.DAILY, date.minusDays(10), date);
            if (bars != null) {
                for (var b : bars) {
                    if (b.date().equals(date) && b.high().doubleValue() > 0)
                        return OptionalDouble.of(b.high().doubleValue());
                }
            }
        } catch (Exception e) {
            LOG.debug("highPrice query failed {} @{}: {}", code, date, e.getMessage());
        }
        return MarketDataAccess.super.highPrice(code, market, date);
    }

    /** 真实日内最低价（K 线）。 */
    @Override
    public OptionalDouble lowPrice(String code, Market market, LocalDate date) {
        try {
            var bars = klineStore.query(code, market, KlineStore.Period.DAILY, date.minusDays(10), date);
            if (bars != null) {
                for (var b : bars) {
                    if (b.date().equals(date) && b.low().doubleValue() > 0)
                        return OptionalDouble.of(b.low().doubleValue());
                }
            }
        } catch (Exception e) {
            LOG.debug("lowPrice query failed {} @{}: {}", code, date, e.getMessage());
        }
        return MarketDataAccess.super.lowPrice(code, market, date);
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

    /** 实时计算 MarketContext（基准 000905 K 线 → timingScore + drawdown）。 */
    private PrecomputedFactorStore.MarketContextRow computeCtx(LocalDate date) {
        var bars = klineStore.query("000905", Market.CN, KlineStore.Period.DAILY,
            date.minusDays(400), date);
        if (bars == null || bars.size() < 20) return null;

        // timingScore: 简化版, 基于MA交叉
        double close = bars.get(bars.size() - 1).close().doubleValue();
        double ma10 = 0, ma20 = 0, ma60 = 0;
        for (int i = bars.size() - 10; i < bars.size(); i++) ma10 += bars.get(i).close().doubleValue();
        for (int i = bars.size() - 20; i < bars.size(); i++) ma20 += bars.get(i).close().doubleValue();
        for (int i = Math.max(0, bars.size() - 60); i < bars.size(); i++) ma60 += bars.get(i).close().doubleValue();
        ma10 /= 10; ma20 /= 20; ma60 /= Math.min(60, bars.size());
        double timingScore = 50;
        if (ma10 > ma20) timingScore += 10;
        if (ma20 > ma60) timingScore += 10;
        if (close > ma60) timingScore += 15;
        else if (close < ma60 * 0.9) timingScore -= 15;

        // drawdown60d
        double max60 = close;
        for (int i = Math.max(0, bars.size() - 60); i < bars.size(); i++) {
            double v = bars.get(i).close().doubleValue();
            if (v > max60) max60 = v;
        }
        double drawdown60 = max60 > 0 ? (max60 - close) / max60 : 0;

        // benchChg: 近20日
        double close20 = bars.get(Math.max(0, bars.size() - 20)).close().doubleValue();
        double benchChg = close20 > 0 ? (close - close20) / close20 : 0;

        return new PrecomputedFactorStore.MarketContextRow(
            date, timingScore, drawdown60, 1, benchChg, Map.of());
    }
}
