package com.jujin.agent.backtest;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.TradingCalendar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.agent.backtest.trade.Order;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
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

    private static final Logger LOG = LoggerFactory.getLogger("com.jujin.agent.backtest");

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

    public BacktestResult run(BacktestConfig config, SignalProvider provider,
                               MarketDataAccess market, PortfolioManager portfolio) {
        return run(config, provider, market, portfolio, null);
    }

    public BacktestResult run(BacktestConfig config, SignalProvider provider,
                               MarketDataAccess market, PortfolioManager portfolio,
                               java.util.function.Consumer<LocalDate> onDay) {
        LOG.info("═══════════════════════════════════════");
        LOG.info(" 回测开始: {} ~ {}", config.startDate(), config.endDate());
        LOG.info(" 策略: {}, 初始资金: {}, 基准: {}",
            strategyName(provider), formatMoney(config.initialCapital()), config.benchmarkCode());
        LOG.info(String.format(" 费率: 佣金%.3f%% 印花税%.3f%% 滑点%.3f%%",
            config.commission() * 100, config.stampTax() * 100, config.slippage() * 100));
        LOG.info("═══════════════════════════════════════");

        var records = new ArrayList<DailyRecord>();
        double benchmarkNav = 1.0;

        int tradeDays = 0;
        int orderDays = 0;
        int totalOrders = 0;
        LocalDate d = config.startDate();
        var pendingOrders = new ArrayList<Order>();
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
                for (var o : pendingOrders) {
                    String code = (o instanceof Order.Enter e) ? e.code()
                        : (o instanceof Order.Exit x) ? x.code()
                        : (o instanceof Order.Adjust a) ? a.code() : "";
                    if (code.isEmpty()) continue;
                    double fp = DEFAULT_FILL.fillPrice(code, d, Market.CN, market);
                    if (fp > 0) fillPrices.put(code, fp);
                }
                portfolio.apply(pendingOrders, snapshot, config, fillPrices);
                todayExecuted = List.copyOf(portfolio.executedToday());
                todayExitFills = portfolio.exitFills();
                pendingOrders.clear();
                orderDays++;
                totalOrders += todayExecuted.size();
            } else {
                todayExecuted = List.of();
            }

            // 3. 调策略: 今日收盘后决策
            var orders = provider.evaluate(d, snapshot,
                portfolio.positions(), portfolio.availableCash());

            // 保存待成交(次日开盘再执行)
            pendingOrders.addAll(orders);

            // 4. 按收盘价重估
            portfolio.revalue(snapshot);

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

        var metrics = computeMetrics(config, records);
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

        return new BacktestResult(config, strategyId, records, metrics);
    }

    // ═══════════════════════════════════════════════════════════════
    // 绩效计算
    // ═══════════════════════════════════════════════════════════════

    private BacktestMetrics computeMetrics(BacktestConfig config, ArrayList<DailyRecord> records) {
        if (records.isEmpty()) return BacktestMetrics.EMPTY;

        var first = records.get(0);
        var last = records.get(records.size() - 1);
        double initialNav = config.initialCapital();

        double totalReturn = (last.nav() - initialNav) / initialNav;
        double benchReturn = (last.benchmarkNav() - 1.0);

        // 年化
        long days = java.time.temporal.ChronoUnit.DAYS.between(config.startDate(), config.endDate());
        double years = Math.max(days / 365.0, 0.1);
        double annReturn = Math.pow(1 + totalReturn, 1 / years) - 1;

        // 期间收益
        double[] returns = new double[records.size()];
        double[] benchReturns = new double[records.size()];
        double prevNav = initialNav;
        double prevBench = 1.0;
        for (int i = 0; i < records.size(); i++) {
            returns[i] = prevNav > 0 ? (records.get(i).nav() - prevNav) / prevNav : 0;
            prevNav = records.get(i).nav();
            benchReturns[i] = prevBench > 0 ? (records.get(i).benchmarkNav() - prevBench) / prevBench : 0;
            prevBench = records.get(i).benchmarkNav();
        }

        // 夏普
        double riskFree = 0.025;
        double avgRet = Arrays.stream(returns).average().orElse(0);
        double variance = returns.length > 1
            ? Arrays.stream(returns).map(r -> Math.pow(r - avgRet, 2)).sum() / (returns.length - 1)
            : 0;
        double stdRet = Math.sqrt(variance);
        double annualFactor = Math.sqrt(252.0);
        double sharpe = stdRet > 0 ? (avgRet * 252 - riskFree) / (stdRet * annualFactor) : 0;

        // Sortino (只考虑下行标准差)
        double downVar = returns.length > 1
            ? Arrays.stream(returns).filter(r -> r < 0).map(r -> Math.pow(r, 2)).sum() / (returns.length - 1)
            : 0;
        double downStd = Math.sqrt(downVar);
        double sortino = downStd > 0 ? (avgRet * 252 - riskFree) / (downStd * annualFactor) : 0;

        // 最大回撤
        double peak = initialNav, maxDd = 0;
        for (var r : records) {
            if (r.nav() > peak) peak = r.nav();
            double dd = (peak - r.nav()) / peak;
            if (dd > maxDd) maxDd = dd;
        }

        // Calmar
        double calmar = maxDd > 0 ? annReturn / maxDd : 0;

        // 胜率（按日）
        long winDays = Arrays.stream(returns).filter(r -> r > 0).count();
        double winRate = returns.length > 0 ? (double) winDays / returns.length : 0;

        // Alpha — 用实际 β 替代硬编码假设
        double benchAnnReturn = Math.pow(1 + benchReturn, 1 / years) - 1;
        double beta = computeBeta(returns, benchReturns);
        double alpha = annReturn - (riskFree + (benchAnnReturn - riskFree) * beta);

        // 交易次数
        int trades = records.stream().mapToInt(r -> r.orders().size()).sum();

        return new BacktestMetrics(
            Math.round(totalReturn * 10000) / 10000.0,
            Math.round(annReturn * 10000) / 10000.0,
            Math.round(benchReturn * 10000) / 10000.0,
            Math.round(alpha * 10000) / 10000.0,
            Math.round(sharpe * 100) / 100.0,
            Math.round(sortino * 100) / 100.0,
            Math.round(maxDd * 10000) / 10000.0,
            Math.round(calmar * 100) / 100.0,
            Math.round(winRate * 1000) / 1000.0,
            records.size(),
            trades);
    }

    private double computeBenchmarkClosePrice(MarketDataAccess market, String code,
                                               LocalDate date, Market mkt) {
        var p1 = market.closingPrice(code, mkt, date.minusDays(1));
        var p2 = market.closingPrice(code, mkt, date);
        if (p1.isEmpty() || p2.isEmpty()) return 0;
        return (p2.getAsDouble() - p1.getAsDouble()) / p1.getAsDouble();
    }

    private static String strategyName(SignalProvider provider) {
        return provider instanceof ScoringSignalProvider sp ? sp.definition().id() : "unknown";
    }

    /**
     * 用组合日收益率和基准日收益率计算实际 β。
     * β = Cov(Rp, Rb) / Var(Rb) — 不足 2 个样本点时退化到 1.0。
     */
    static double computeBeta(double[] portfolioReturns, double[] benchmarkReturns) {
        int n = Math.min(portfolioReturns.length, benchmarkReturns.length);
        if (n < 2) return 1.0;

        double avgP = 0, avgB = 0;
        for (int i = 0; i < n; i++) { avgP += portfolioReturns[i]; avgB += benchmarkReturns[i]; }
        avgP /= n; avgB /= n;

        double cov = 0, varB = 0;
        for (int i = 0; i < n; i++) {
            double dp = portfolioReturns[i] - avgP;
            double db = benchmarkReturns[i] - avgB;
            cov += dp * db;
            varB += db * db;
        }
        if (varB < 1e-15) return 1.0; // 基准无波动 → 退化
        return cov / varB;
    }

    private static String formatMoney(double v) {
        if (Math.abs(v) >= 1_0000_0000) return String.format("%.2f亿", v / 1_0000_0000);
        if (Math.abs(v) >= 1_0000) return String.format("%.2f万", v / 1_0000);
        return String.format("%.2f", v);
    }

    private static String pct1(double v) { return String.format("%.1f", Math.round(v * 10) / 10.0); }

    private static double round2(double v) { return Math.round(v * 100) / 100.0; }
}
