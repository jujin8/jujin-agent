package com.jujin.agent.quant.backtest;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.IndexCatalog;
import com.jujin.agent.data.TradingCalendar;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.MarketDailyStore;
import com.jujin.agent.data.db.MarketDailyStore.SnapshotRow;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import com.jujin.agent.data.db.PrecomputedFactorStore.MarketContextRow;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;

/**
 * 默认市场数据实现 — 三级数据源，按优先级读取：
 *
 * <ol>
 *   <li><b>市场快照库</b>（{@link MarketDailyStore}，store/market.mv.db）：
 *       按交易日打包的全市场快照（价格/停牌/成交/涨跌停区间），回测热路径主源，
 *       单日一个 BLOB 解码为内存 Map，不再逐日查 H2 或零散读 K 线文件；</li>
 *   <li><b>预计算库</b>（{@link PrecomputedFactorStore}，主库 fundamentals 内）：
 *       stock_daily_meta 历史兜底路径；</li>
 *   <li><b>K 线文件</b>（{@link KlineStore}）：两者均无数据时的最终兜底。</li>
 * </ol>
 */
public final class KlineMarketDataAccess implements MarketDataAccess {

    private static final Logger LOG = LoggerFactory.getLogger(KlineMarketDataAccess.class);

    private final KlineStore klineStore;               // 最终兜底
    private final PrecomputedFactorStore precomputedStore;  // 旧库兜底
    private final MarketDailyStore marketStore;        // 主数据源（可为 null）

    /** 解码后的每日快照矩阵缓存: date → 并行数组矩阵（回测生命周期内存驻留）。 */
    private final Map<LocalDate, MarketDailyStore.SnapshotMatrix> chunkCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** 基准指数独立价格系列（code → date → close）：指数不进交易宇宙，只作收益基准。 */
    private final Map<String, Map<LocalDate, Double>> benchmarkSeriesCache =
        new java.util.concurrent.ConcurrentHashMap<>();

    /** 旧路径（预计算库）快照缓存。 */
    private final Map<LocalDate, MarketSnapshot> snapshotCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** 预计算市场上下文缓存（preloadRange 预加载）。 */
    private final Map<LocalDate, MarketContextRow> ctxCache = new HashMap<>();

    /** 市场宽度缓存: date → 全市场中位个股20日涨幅（"整体弱"的最直接度量）。 */
    private final Map<LocalDate, Double> widthCache = new HashMap<>();

    @Inject
    public KlineMarketDataAccess(KlineStore klineStore,
                                 PrecomputedFactorStore precomputedStore,
                                 MarketDailyStore marketStore) {
        this.klineStore = klineStore;
        this.precomputedStore = precomputedStore;
        this.marketStore = marketStore;
    }

    /** 兼容旧构造（无 market 库时纯回退模式）。 */
    public KlineMarketDataAccess(KlineStore klineStore, PrecomputedFactorStore precomputedStore) {
        this(klineStore, precomputedStore, null);
    }

    /**
     * 回测启动前一次性加载一段日期范围的市场上下文到 {@link #ctxCache}，
     * 并把快照矩阵整段解码驻留内存（预热，避免逐日惰性解码的零星开销）。
     */
    public void preloadRange(LocalDate from, LocalDate to) {
        if (marketStore == null && precomputedStore == null) return;
        if (marketStore != null) {
            ctxCache.putAll(marketStore.getAllMarketContexts(from, to));
            long t0 = System.currentTimeMillis();
            chunkCache.putAll(marketStore.getAllChunkMatrices(from, to));
            if (!chunkCache.isEmpty())
                LOG.info("Preloaded {} daily chunk matrices [{}, {}] in {}ms",
                    chunkCache.size(), from, to, System.currentTimeMillis() - t0);
        }
        if (precomputedStore != null) {
            precomputedStore.getAllMarketContexts(from, to).forEach(ctxCache::putIfAbsent);
        }

        // 补算缺失日期的 MarketContext（仅交易日 — 历史缺陷：周末行被回写污染 H2）
        var d = from;
        int filled = 0;
        while (!d.isAfter(to)) {
            if (TradingCalendar.isTradingDay(d, Market.CN) && !ctxCache.containsKey(d)) {
                var ctx = computeCtx(d);
                if (ctx != null) {
                    ctxCache.put(d, ctx);
                    try {
                        // 单写方：只写 market 快照库（主库 market_context 已不再写入）
                        if (marketStore != null) marketStore.upsertMarketContext(ctx);
                        filled++;
                    } catch (Exception ignored) {}
                }
            }
            d = d.plusDays(1);
        }
        if (filled > 0) LOG.info("实时补算 MarketContext {} 天, 已回写", filled);
        LOG.info("Preloaded {} market contexts [{}, {}]", ctxCache.size(), from, to);

        // 市场宽度: 全市场中位个股 20 日涨幅（快照矩阵全区间已驻留, 一次算完）
        if (marketStore != null && !chunkCache.isEmpty()) {
            long t0 = System.currentTimeMillis();
            computeWidthCache();
            LOG.info("市场宽度计算完成: {} 天, {}ms", widthCache.size(), System.currentTimeMillis() - t0);
        }
    }

    /**
     * 市场宽度 = 当日全市场中位个股 20 日涨幅。
     * 诊断实证: 中位 20 日涨幅 < -1.5% 时市场赚钱效应消失, 未来 20 日
     * 阴跌概率大(-2%~+0.5% 中位区 fwd20 均值 -1.9%~-2.3%); 这是比
     * 指数 20 日涨幅更强的"整体弱"信号(模拟: 宽度<-1.5% 次日空仓
     * 全周期 -23.4% → +30.7%)。
     */
    private void computeWidthCache() {
        var dates = new ArrayList<>(chunkCache.keySet());
        java.util.Collections.sort(dates);
        for (int i = 20; i < dates.size(); i++) {
            var cur = chunkCache.get(dates.get(i));
            var prev = chunkCache.get(dates.get(i - 20));
            if (cur == null || prev == null || cur.size() < 100) continue;
            var chgs = new ArrayList<Double>(cur.size());
            for (int k = 0; k < cur.size(); k++) {
                String code = cur.codes()[k];
                double c0 = cur.close()[k];
                if (c0 <= 0) continue;
                int j = prev.indexOf(code);
                if (j < 0 || prev.close()[j] <= 0) continue;
                chgs.add(c0 / prev.close()[j] - 1);
            }
            if (chgs.size() < 100) continue;
            java.util.Collections.sort(chgs);
            widthCache.put(dates.get(i), chgs.get(chgs.size() / 2));
        }
    }

    @Override
    public MarketSnapshot snapshot(LocalDate date, Market market) {
        var cached = snapshotCache.get(date);
        if (cached != null) return cached;

        var ctx = resolveCtx(date);

        // ── 主路径：市场快照库（单日打包 BLOB → 并行数组矩阵） ──
        var matrix = chunkCache.computeIfAbsent(date,
            d -> marketStore != null ? marketStore.getDailyChunkMatrix(d).orElse(null) : null);
        if (matrix != null) {
            var prices = new HashMap<String, Double>();
            var suspensions = new HashMap<String, Boolean>();
            for (int i = 0; i < matrix.size(); i++) {
                if (matrix.close()[i] > 0) prices.put(matrix.codes()[i], matrix.close()[i]);
                else suspensions.put(matrix.codes()[i], true);
            }
            return new MarketSnapshot(date, market, prices,
                ctx.sectorHeat(), suspensions, ctx.benchmarkChange(), 0.0,
                ctx.timingScore(), ctx.drawdown60d(), ctx.trendRegime(),
                widthCache.getOrDefault(date, 0.0), this);
        }

        // ── 回退：预计算库 stock_daily_meta（迁移前历史） ──
        if (precomputedStore != null) {
            var allPrices = precomputedStore.getAllPricesForDate(date);
            var prices = new HashMap<String, Double>();
            var suspensions = new HashMap<String, Boolean>();
            for (var entry : allPrices.entrySet()) {
                String code = entry.getKey();
                var pr = entry.getValue();
                if (pr.closePrice() > 0) prices.put(code, pr.closePrice());
                else suspensions.put(code, true);
            }
            var snapshot = new MarketSnapshot(date, market, prices,
                ctx.sectorHeat(), suspensions, ctx.benchmarkChange(), 0.0,
                ctx.timingScore(), ctx.drawdown60d(), ctx.trendRegime(),
                widthCache.getOrDefault(date, 0.0), this);
            snapshotCache.put(date, snapshot);
            return snapshot;
        }

        throw new IllegalStateException(
            "MarketDailyStore 未配置且 PrecomputedFactorStore 未配置。回测前必须先运行预计算。\n"
            + "  请在 CLI 执行: fa precompute --from YYYY-MM-DD --to YYYY-MM-DD");
    }

    /** 解析市场上下文：内存缓存 → market 库 → 预计算库 → 实时补算。 */
    private MarketContextRow resolveCtx(LocalDate date) {
        var ctx = ctxCache.get(date);
        if (ctx != null) return ctx;
        if (marketStore != null) {
            ctx = marketStore.getMarketContext(date).orElse(null);
            if (ctx != null) { ctxCache.put(date, ctx); return ctx; }
        }
        if (precomputedStore != null) {
            ctx = precomputedStore.getMarketContext(date).orElse(null);
            if (ctx != null) { ctxCache.put(date, ctx); return ctx; }
            ctx = computeCtx(date);
            if (ctx != null) { ctxCache.put(date, ctx); return ctx; }
        }
        throw new IllegalStateException(
            "缺少 " + date + " 的预计算市场上下文数据。\n"
            + "  请运行: fa precompute --from YYYY-MM-DD --to YYYY-MM-DD");
    }

    @Override
    public OptionalDouble closingPrice(String code, Market market, LocalDate date) {
        // 0. 基准指数：独立系列，直接读 K 线文件，不依赖 chunk/旧表
        if (IndexCatalog.isCnBenchmark(code)) {
            return benchmarkClosingPrice(code, date);
        }
        // 1. 市场快照库（解码后的 chunk 矩阵内存）
        var matrix = chunkCache.get(date);
        if (matrix != null) {
            var r = matrix.get(code);
            if (r != null && r.closePrice() > 0)
                return OptionalDouble.of(r.closePrice());
            for (int i = 1; i <= 10; i++) {
                var prev = chunkCache.get(date.minusDays(i));
                if (prev == null) continue;
                var pr = prev.get(code);
                if (pr != null && pr.closePrice() > 0)
                    return OptionalDouble.of(pr.closePrice());
            }
            // 当日 chunk 已存在 = 当天完整市场截面；该股不在 → 停牌/退市，直接判无价，
            // 不再下探 H2（否则 garp 入场循环 4700 候选/天 × 11 点查 ≈ 90s/回测）
            return OptionalDouble.empty();
        }
        // 2. 预计算库点查（旧数据）
        if (precomputedStore != null) {
            var pr = precomputedStore.getPrice(code, date);
            if (pr.isPresent() && pr.get().closePrice() > 0)
                return OptionalDouble.of(pr.get().closePrice());
            for (int i = 1; i <= 10; i++) {
                pr = precomputedStore.getPrice(code, date.minusDays(i));
                if (pr.isPresent() && pr.get().closePrice() > 0)
                    return OptionalDouble.of(pr.get().closePrice());
            }
        }
        // 3. K 线回退（预计算未运行/未覆盖时）
        return closingPriceFallback(code, market, date);
    }

    /** 基准指数收盘价系列 — 首次访问整文件加载一次（5000 根 ≈ 1ms），之后纯内存。 */
    private OptionalDouble benchmarkClosingPrice(String code, LocalDate date) {
        var series = benchmarkSeriesCache.computeIfAbsent(code, c -> {
            var bars = loadBenchmarkSeries(c);
            var m = new HashMap<LocalDate, Double>(bars.size());
            for (var b : bars) m.put(b.date(), b.close().doubleValue());
            return m;
        });
        var v = series.get(date);
        if (v != null && v > 0) return OptionalDouble.of(v);
        for (int i = 1; i <= 10; i++) {
            var pv = series.get(date.minusDays(i));
            if (pv != null && pv > 0) return OptionalDouble.of(pv);
        }
        return OptionalDouble.empty();
    }

    /**
     * 加载基准指数日线 — 优先 index 子目录（严格分离布局），
     * 为空时回退根目录（历史采集写入的兼容布局，如 399006.bin）。
     */
    private List<com.jujin.agent.data.KLineBar> loadBenchmarkSeries(String code) {
        var from = LocalDate.of(2000, 1, 1);
        var to = LocalDate.now().plusDays(1);
        var bars = klineStore.queryIndex(code, Market.CN, KlineStore.Period.DAILY, from, to);
        if (!bars.isEmpty()) return bars;
        var fallback = klineStore.query(code, Market.CN, KlineStore.Period.DAILY, from, to);
        if (!fallback.isEmpty()) {
            LOG.info("基准指数 {} 走根目录回退（{} 根）", code, fallback.size());
        }
        return fallback;
    }

    /**
     * 当日开盘价 — 成交路径专用。
     *
     * <p>严格只取当日价格：当日 chunk 完整而该股缺席（停牌/退市）→ 返回 empty，
     * 由引擎按"无法成交"处理（挂单重排，不回退历史价）。
     * （历史缺陷：回看 10 日会把停牌股以停牌前的陈旧开盘价"成交" —
     * 回测中出现现实中不可能发生的停牌日成交，止损/调仓价失真。）
     */
    @Override
    public OptionalDouble openPrice(String code, Market market, LocalDate date) {
        var matrix = chunkCache.get(date);
        if (matrix != null) {
            var r = matrix.get(code);
            if (r != null && r.openPrice() > 0)
                return OptionalDouble.of(r.openPrice());
            return OptionalDouble.empty();  // chunk 完整 → 停牌/退市，无当日开盘价 = 无法成交
        }
        if (precomputedStore != null) {
            var pr = precomputedStore.getPrice(code, date);
            if (pr.isPresent() && pr.get().openPrice() > 0)
                return OptionalDouble.of(pr.get().openPrice());
        }
        return openPriceFallback(code, market, date);
    }

    @Override
    public OptionalDouble lastAvailablePrice(String code, Market market, LocalDate date, int maxLookback) {
        var matrix = chunkCache.get(date);
        if (matrix != null) {
            for (int i = 0; i <= maxLookback; i++) {
                var prev = chunkCache.get(date.minusDays(i));
                if (prev == null) continue;
                var pr = prev.get(code);
                if (pr != null && pr.closePrice() > 0)
                    return OptionalDouble.of(pr.closePrice());
            }
            return OptionalDouble.empty();  // chunk 完整 → 无价即停牌
        }
        if (precomputedStore != null) {
            for (int i = 0; i <= maxLookback; i++) {
                var pr = precomputedStore.getPrice(code, date.minusDays(i));
                if (pr.isPresent() && pr.get().closePrice() > 0)
                    return OptionalDouble.of(pr.get().closePrice());
            }
        }
        return lastAvailablePriceFallback(code, market, date, maxLookback);
    }

    @Override
    public OptionalDouble volume(String code, Market market, LocalDate date) {
        var matrix = chunkCache.get(date);
        if (matrix != null) {
            var r = matrix.get(code);
            if (r != null) return OptionalDouble.of(r.volume());  // 当日有快照: 真实成交量(可能为 0)
            return OptionalDouble.empty();  // chunk 存在但该股不在 → 无数据放行
        }
        try {
            var bars = klineStore.query(code, market, KlineStore.Period.DAILY, date.minusDays(10), date);
            if (bars != null) {
                for (var b : bars) {
                    if (b.date().equals(date))
                        return OptionalDouble.of(b.volume());
                }
                if (!bars.isEmpty()) return OptionalDouble.of(0);
            }
        } catch (Exception e) {
            LOG.debug("volume query failed {} @{}: {}", code, date, e.getMessage());
        }
        return OptionalDouble.empty();
    }

    @Override
    public List<com.jujin.agent.data.KLineBar> historyBars(String code, Market market,
                                                           LocalDate from, LocalDate to) {
        var bars = klineStore.query(code, market, KlineStore.Period.DAILY, from, to);
        return bars != null ? bars : List.of();
    }

    /** 基准指数 20 日涨幅 — 用 index 子目录序列（含根目录回退），过热闸门用。 */
    @Override
    public double benchmarkChange20d(String benchmarkCode, LocalDate date) {
        var bars = loadBenchmarkSeries(benchmarkCode);
        var window = bars.stream()
            .filter(b -> !b.date().isAfter(date) && !b.date().isBefore(date.minusDays(40)))
            .toList();
        if (window.size() < 20) return 0;
        double p0 = window.get(window.size() - 20).close().doubleValue();
        double p1 = window.get(window.size() - 1).close().doubleValue();
        return p0 > 0 ? p1 / p0 - 1 : 0;
    }

    /** 基准指数单日涨幅 — 清仓冷却的暴涨解除用（K 线序列独立于 chunk）。 */
    @Override
    public double benchmarkChange1d(String benchmarkCode, LocalDate date) {
        var bars = loadBenchmarkSeries(benchmarkCode);
        var window = bars.stream()
            .filter(b -> !b.date().isAfter(date) && !b.date().isBefore(date.minusDays(10)))
            .toList();
        if (window.size() < 2) return 0;
        double p0 = window.get(window.size() - 2).close().doubleValue();
        double p1 = window.get(window.size() - 1).close().doubleValue();
        return p0 > 0 ? p1 / p0 - 1 : 0;
    }

    /** 基准指数 MA20<MA60 — 均线否决(禁买入)的短期弱势条件。 */
    @Override
    public boolean benchmarkMa20BelowMa60(String benchmarkCode, LocalDate date) {
        var bars = loadBenchmarkSeries(benchmarkCode);
        var window = bars.stream()
            .filter(b -> !b.date().isAfter(date) && !b.date().isBefore(date.minusDays(400)))
            .toList();
        if (window.size() < 60) return false;
        int n = window.size();
        double ma20 = 0, ma60 = 0;
        for (int i = n - 20; i < n; i++) ma20 += window.get(i).close().doubleValue();
        for (int i = n - 60; i < n; i++) ma60 += window.get(i).close().doubleValue();
        return ma20 / 20 < ma60 / 60;
    }

    /** 基准指数 MA20<MA200 — 宽度清仓的长期弱势条件。 */
    @Override
    public boolean benchmarkMa20BelowMa200(String benchmarkCode, LocalDate date) {
        var bars = loadBenchmarkSeries(benchmarkCode);
        var window = bars.stream()
            .filter(b -> !b.date().isAfter(date) && !b.date().isBefore(date.minusDays(400)))
            .toList();
        if (window.size() < 200) return false;
        int n = window.size();
        double ma20 = 0, ma200 = 0;
        for (int i = n - 20; i < n; i++) ma20 += window.get(i).close().doubleValue();
        for (int i = n - 200; i < n; i++) ma200 += window.get(i).close().doubleValue();
        return ma20 / 20 < ma200 / 200;
    }

    /** 基准指数均线空头排列(MA20<MA60<MA200) — 结构性熊市识别用。 */
    @Override
    public boolean benchmarkBearishMA(String benchmarkCode, LocalDate date) {
        var bars = loadBenchmarkSeries(benchmarkCode);
        var window = bars.stream()
            .filter(b -> !b.date().isAfter(date) && !b.date().isBefore(date.minusDays(400)))
            .toList();
        if (window.size() < 200) return false;
        int n = window.size();
        double ma20 = 0, ma60 = 0, ma200 = 0;
        for (int i = n - 20; i < n; i++) ma20 += window.get(i).close().doubleValue();
        for (int i = n - 60; i < n; i++) ma60 += window.get(i).close().doubleValue();
        for (int i = n - 200; i < n; i++) ma200 += window.get(i).close().doubleValue();
        ma20 /= 20; ma60 /= 60; ma200 /= 200;
        return ma20 < ma60 && ma60 < ma200;
    }

    /** 真实日内最高价 — 优先当日快照，其次 K 线。 */
    @Override
    public OptionalDouble highPrice(String code, Market market, LocalDate date) {
        var matrix = chunkCache.get(date);
        if (matrix != null) {
            var r = matrix.get(code);
            if (r != null && r.highPrice() > 0) return OptionalDouble.of(r.highPrice());
        }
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

    /** 真实日内最低价 — 优先当日快照，其次 K 线。 */
    @Override
    public OptionalDouble lowPrice(String code, Market market, LocalDate date) {
        var matrix = chunkCache.get(date);
        if (matrix != null) {
            var r = matrix.get(code);
            if (r != null && r.lowPrice() > 0) return OptionalDouble.of(r.lowPrice());
        }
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
        // 与 openPrice 语义一致：仅当日开盘价，不回看历史（停牌日不成交）
        var bars = klineStore.query(code, market, KlineStore.Period.DAILY,
            date.minusDays(100), date.plusDays(10));
        if (bars != null) {
            for (var b : bars) {
                if (b.date().equals(date)) {
                    double p = b.open().doubleValue();
                    if (p > 0) return OptionalDouble.of(p);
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

    /**
     * 实时计算 MarketContext（基准 000905 K 线 → timingScore + drawdown）。
     *
     * <p>严格 point-in-time：只使用 ≤ date 的基准数据。
     * （历史缺陷：曾用截至今天的全量序列计算历史日期的择时上下文，并把"今天的
     * MA/回撤/涨幅"回填给缺失日 — 前视偏差。现在统一走 filtered 窗口。）
     */
    private MarketContextRow computeCtx(LocalDate date) {
        var bars = loadBenchmarkSeries("000905");
        var filtered = bars.stream()
            .filter(b -> !b.date().isBefore(date.minusDays(400)) && !b.date().isAfter(date))
            .toList();
        if (filtered.size() < 20) return null;

        // 与 FactorPrecomputeService.computeMarketContext 完全同口径（统一择时实现）：
        // 修复前此处用简化公式（MA 交叉 ±10/±15、regime 恒 1、benchChange 用 20 日涨幅），
        // 与预计算的 TimingScoreUtil 四维度公式（趋势/波动/回撤/量比）+ regime + 日涨幅
        // 不一致 → 预计算范围外的日期（resolveCtx 实时补算路径）择时分/regime 与范围内跳变。
        double timingScore = com.jujin.agent.quant.TimingScoreUtil.score(filtered);

        int n = filtered.size();
        double today = filtered.get(n - 1).close().doubleValue();
        double max60 = today;
        for (int i = Math.max(0, n - 60); i < n; i++) {
            double v = filtered.get(i).close().doubleValue();
            if (v > max60) max60 = v;
        }
        double drawdown60 = max60 > 0 ? (max60 - today) / max60 : 0;

        int regime = 1;
        if (n >= 200) {
            regime = switch (com.jujin.agent.quant.TimingScoreUtil.regime(filtered)) {
                case BULL -> 2;
                case BEAR -> 0;
                default -> 1;
            };
        }

        double benchChg = 0;
        if (n >= 2) {
            double p1 = filtered.get(n - 2).close().doubleValue();
            double p2 = filtered.get(n - 1).close().doubleValue();
            benchChg = p1 > 0 ? (p2 - p1) / p1 : 0;
        }

        return new MarketContextRow(
            date, timingScore, drawdown60, regime, benchChg, Map.of());
    }
}
