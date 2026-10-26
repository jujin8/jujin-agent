package com.jujin.agent.quant.backtest;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.TradingCalendar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.agent.quant.backtest.trade.Order;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 回测引擎 — 不关心信号来源，只管按交易日推进并记账。
 *
 * <h3>输入契约</h3>
 * <ol>
 *   <li>{@link BacktestConfig} — 时空边界 + 费用</li>
 *   <li>{@link SignalProvider} — 每日决策</li>
 *   <li>{@link MarketDataAccess} — 市场数据</li>
 *   <li>{@link PortfolioManager} — 组合状态机</li>
 * </ol>
 *
 * <h3>两类信号源</h3>
 * <ul>
 *   <li>{@code ScoringSignalProvider} — 评分驱动（组合回测）</li>
 *   <li>{@code DiagnosisSignalProvider} — LLM 诊断驱动（单股回测，analyst 模块）</li>
 * </ul>
 */
public final class BacktestEngine {

    private static final Logger LOG = LoggerFactory.getLogger("com.jujin.agent.quant.backtest");
    /** 交易记录专用 logger —— 与 PortfolioManagerImpl.TRADE 同名，落独立文件 logs/backtest-trade.log。 */
    private static final Logger TRADE = LoggerFactory.getLogger("com.jujin.agent.backtest.trade");

    /**
     * 多回测并发进度表。
     */
    private static final ProgressTracker DEFAULT_TRACKER = ProgressTracker.defaultTracker();

    /**
     * 初始化一次回测的进度追踪。
     *
     * @return 8 字符唯一 runId，贯穿回测全生命周期：
     *         进度轮询、结果持久化（嵌入文件名）、错误诊断
     */
    public static String initProgress(String strategyId, int totalDays) {
        return DEFAULT_TRACKER.init(strategyId, totalDays);
    }

    /**
     * 更新进度 — 由虚拟线程中的每日回调调用。
     */
    public static void updateProgress(String runId, int day, String date) {
        var p = DEFAULT_TRACKER.get(runId);
        if (p.running()) DEFAULT_TRACKER.update(runId, day, p.strategyId(), p.totalDays(), date);
    }

    /** 成功完成时从进度表移除。 */
    public static void finishProgress(String runId) { DEFAULT_TRACKER.finish(runId); }

    /**
     * 失败时标记错误状态。不清除进度条目，保留供 CLI
     * ({@code fa b --runId}) 读取 {@code "ERROR: ..."} 前缀的诊断信息。
     */
    public static void failProgress(String runId, String error) { DEFAULT_TRACKER.fail(runId, error); }

    public static BacktestProgress getProgress(String runId) {
        return DEFAULT_TRACKER.get(runId);
    }

    /** 是否有正在运行的回测（调度器用，避免重复启动）。 */
    public static boolean hasActive() {
        return DEFAULT_TRACKER.hasActive();
    }

    public record BacktestProgress(boolean running, String strategyId,
                                    int currentDay, int totalDays, String date) {}

    public BacktestEngine() {}

    /**
     * 运行回测。
     *
     * @param config    时空边界 + 费用配置
     * @param provider  信号源
     * @param market    市场数据访问
     * @param portfolio 组合管理器（已初始化现金）
     * @return 回测结果
     */
    private static final FillModel DEFAULT_FILL = FillModel.nextOpen();

    /** 未成交订单的最大重排次数（停牌/无开盘价时顺延，超过后丢弃并记录）。 */
    private static final int MAX_FILL_RETRY = 3;

    /** 待成交订单 + 重试计数。 */
    private record PendingOrder(Order order, int attempts) {}

    public BacktestResult run(BacktestConfig config, SignalProvider provider,
                               MarketDataAccess market, PortfolioManager portfolio) {
        return run(config, provider, market, portfolio, null, BacktestEventSink.noop());
    }

    public BacktestResult run(BacktestConfig config, SignalProvider provider,
                               MarketDataAccess market, PortfolioManager portfolio,
                               java.util.function.Consumer<LocalDate> onDay) {
        return run(config, provider, market, portfolio, onDay, BacktestEventSink.noop());
    }

    /**
     * 全参数运行 — 支持事件出口（生命周期/成交事件，app 层桥接 EventBus）。
     *
     * @param sink 事件出口（默认 no-op；app 模块用 {@code BacktestEventBridge} 发布到 EventBus）
     */
    public BacktestResult run(BacktestConfig config, SignalProvider provider,
                               MarketDataAccess market, PortfolioManager portfolio,
                               java.util.function.Consumer<LocalDate> onDay,
                               BacktestEventSink sink) {
        BacktestEventSink events = sink != null ? sink : BacktestEventSink.noop();
        LOG.info("═══════════════════════════════════════");
        LOG.info(" 回测开始: {} ~ {}", config.startDate(), config.endDate());
        LOG.info(" 策略: {}, 初始资金: {}, 基准: {}",
            strategyName(provider), formatMoney(config.initialCapital()), config.benchmarkCode());
        LOG.info(String.format(" 费率: 佣金%.3f%% 印花税%.3f%% 滑点%.3f%%",
            config.commission() * 100, config.stampTax() * 100, config.slippage() * 100));
        LOG.info("═══════════════════════════════════════");
        // 交易流水文件（logs/backtest-trade.log）的首尾锚点 —— 文件里混跑多个 run 时可按此分段
        TRADE.info("[run-start] {} {} ~ {} 初始资金 {} 基准 {}",
            provider.strategyId(), config.startDate(), config.endDate(),
            formatMoney(config.initialCapital()), config.benchmarkCode());

        events.onStarted(provider.strategyId(),
            (int) java.time.temporal.ChronoUnit.DAYS.between(config.startDate(), config.endDate()),
            config.startDate(), config.endDate());

        var records = new ArrayList<DailyRecord>();
        double benchmarkNav = 1.0;

        int tradeDays = 0;
        int orderDays = 0;
        int totalOrders = 0;
        LocalDate d = config.startDate();
        var pendingOrders = new ArrayList<PendingOrder>();
        try {
        while (!d.isAfter(config.endDate())) {
            if (!TradingCalendar.isTradingDay(d, Market.CN)) { d = d.plusDays(1); continue; }
            tradeDays++;
            if (onDay != null) onDay.accept(d);

            // 1. 获取今日市场快照(含收盘价)
            var snapshot = market.snapshot(d, Market.CN);

            // 2. 执行上交易日的待成交订单(次日开盘成交, 消除前视偏差)
            List<Order> todayExecuted;
            Map<String, PortfolioManager.ExitFill> todayExitFills = Map.of();
            if (!pendingOrders.isEmpty()) {
                var fillPrices = new HashMap<String, Double>();
                for (var po : pendingOrders) {
                    String code = orderCode(po.order());
                    if (code.isEmpty()) continue;
                    double fp = DEFAULT_FILL.fillPrice(code, d, Market.CN, market);
                    if (fp > 0) fillPrices.put(code, fp);
                }
                portfolio.apply(pendingOrders.stream().map(PendingOrder::order).toList(),
                    snapshot, config, fillPrices);
                todayExecuted = List.copyOf(portfolio.executedToday());
                todayExitFills = portfolio.exitFills();

                // 未成交订单（停牌/无开盘价/涨跌停被拒）→ 重排队, 超过上限丢弃并记录
                var requeued = new ArrayList<PendingOrder>();
                for (var po : pendingOrders) {
                    if (isExecuted(todayExecuted, po.order())) continue;
                    if (po.attempts() < MAX_FILL_RETRY) {
                        requeued.add(new PendingOrder(po.order(), po.attempts() + 1));
                    } else {
                        LOG.info("丢弃未成交订单(重试{}次) {} @{} — 停牌或连续无法成交",
                            MAX_FILL_RETRY, orderCode(po.order()), d);
                    }
                }
                pendingOrders = requeued;
                orderDays++;
                totalOrders += todayExecuted.size();
            } else {
                todayExecuted = List.of();
            }

            // 3. 调策略: 今日收盘后决策
            var orders = provider.evaluate(d, snapshot,
                portfolio.positions(), portfolio.availableCash());

            // 保存待成交(次日开盘再执行)
            for (var o : orders) pendingOrders.add(new PendingOrder(o, 0));

            // 4. 按收盘价重估
            portfolio.revalue(snapshot);
            // 成交事件在重估后发布 — nav 与当日 DailyRecord.nav 口径一致
            if (!todayExecuted.isEmpty()) {
                events.onOrderExecuted(d, todayExecuted, todayExitFills, portfolio.nav());
            }

            // 5. 基准累计
            double benchPercentChange = computeBenchmarkClosePrice(market, config.benchmarkCode(), d, Market.CN);
            benchmarkNav *= (1 + benchPercentChange);

            // 6. 记录
            double totalPositionValue = portfolio.positions().stream()
                .mapToDouble(Position::marketValue).sum();
            records.add(new DailyRecord(d, portfolio.nav(), benchmarkNav,
                portfolio.availableCash(), totalPositionValue,
                portfolio.todayFees(), portfolio.positions(), todayExecuted, todayExitFills));

            // 每日日志：有交易时打明细，每30天打快照
            if (!orders.isEmpty() || !todayExecuted.isEmpty()) {
                LOG.info("── {} (第{}日) 持仓{}只 NAV={} 现金={} ──",
                    d, tradeDays, portfolio.positionCount(),
                    formatMoney(portfolio.nav()), formatMoney(portfolio.availableCash()));
            } else if (tradeDays % 30 == 0) {
                LOG.info("   {} │ 第{}日 NAV={} 收益={}% 持仓={}",
                    d, tradeDays, formatMoney(portfolio.nav()),
                    pct1(portfolio.nav() / config.initialCapital() - 1), portfolio.positionCount());
            }

            d = d.plusDays(1);
        }
        } catch (RuntimeException e) {
            events.onFailed(e.getMessage());  // 引擎内失败也发事件（handler catch 兜底外部异常）
            throw e;
        }

        var metrics = new PerformanceAnalyzer().compute(config, records);
        TRADE.info("[run-end] {} 交易日 {} │ 总交易笔数 {} │ 总收益 {}%",
            provider.strategyId(), tradeDays, totalOrders, pct1(metrics.totalReturn() * 100));
        LOG.info("═══════════════════════════════════════");
        LOG.info(" 回测完成");
        LOG.info(" 交易日: {} │ 调仓日: {} │ 总交易笔数: {}", tradeDays, orderDays, totalOrders);
        LOG.info(" 总收益: {}% (基准 {}%)",
            pct1(metrics.totalReturn() * 100), pct1(metrics.benchmarkReturn() * 100));
        LOG.info(" 年化: {}% │ Alpha: {}% │ 夏普: {} │ 卡玛: {}",
            pct1(metrics.annualizedReturn() * 100), pct1(metrics.alpha() * 100),
            round2(metrics.sharpe()), round2(metrics.calmar()));
        LOG.info(" 最大回撤: {}% │ 胜率: {}%",
            pct1(metrics.maxDrawdown() * 100), pct1(metrics.winRate() * 100));
        LOG.info("═══════════════════════════════════════");

        // 确定 strategyId
        String strategyId = provider.strategyId();

        var result = new BacktestResult(config, strategyId, records, metrics);
        events.onCompleted(result);
        return result;
    }

    private double computeBenchmarkClosePrice(MarketDataAccess market, String code,
                                               LocalDate date, Market mkt) {
        var p1 = market.closingPrice(code, mkt, date.minusDays(1));
        var p2 = market.closingPrice(code, mkt, date);
        if (p1.isEmpty() || p2.isEmpty()) return 0;
        return (p2.getAsDouble() - p1.getAsDouble()) / p1.getAsDouble();
    }

    /** 订单对应的股票代码。 */
    private static String orderCode(Order o) {
        return switch (o) {
            case Order.Enter e -> e.code();
            case Order.Exit x -> x.code();
            case Order.Adjust a -> a.code();
        };
    }

    /** 订单是否已在今日执行列表（按 类型+代码(+调仓类型) 匹配）。 */
    private static boolean isExecuted(List<Order> executed, Order pending) {
        for (var e : executed) {
            if (e.getClass() != pending.getClass()) continue;
            if (!orderCode(e).equals(orderCode(pending))) continue;
            if (e instanceof Order.Adjust pa && pending instanceof Order.Adjust a
                && pa.type() != a.type()) continue;
            return true;
        }
        return false;
    }

    private static String strategyName(SignalProvider provider) {
        return provider instanceof ScoringSignalProvider sp ? sp.strategyId() : "unknown";
    }

    private static String formatMoney(double v) {
        if (Math.abs(v) >= 1_0000_0000) return String.format("%.2f亿", v / 1_0000_0000);
        if (Math.abs(v) >= 1_0000) return String.format("%.2f万", v / 1_0000);
        return String.format("%.2f", v);
    }

    private static String pct1(double v) { return String.format("%.1f", Math.round(v * 10) / 10.0); }

    private static double round2(double v) { return Math.round(v * 100) / 100.0; }
}
