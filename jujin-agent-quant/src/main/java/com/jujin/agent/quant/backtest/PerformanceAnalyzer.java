package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.AdjustType;
import com.jujin.agent.quant.backtest.trade.Order;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 绩效分析器 — 从逐日记录计算汇总指标（Backtrader Analyzer / empyrical 范式）。
 *
 * <p>与引擎解耦：引擎只产出 {@link DailyRecord} 序列，指标计算独立演进。
 * 口径见 {@link BacktestMetrics}。
 */
public final class PerformanceAnalyzer {

    /** 无风险利率（年化）— 可配置，默认 2.5%。 */
    private final double riskFreeRate;

    public PerformanceAnalyzer() { this(0.025); }

    public PerformanceAnalyzer(double riskFreeRate) { this.riskFreeRate = riskFreeRate; }

    public BacktestMetrics compute(BacktestConfig config, List<DailyRecord> records) {
        if (records.isEmpty()) return BacktestMetrics.EMPTY;

        var first = records.get(0);
        var last = records.get(records.size() - 1);
        double initialNav = config.initialCapital();
        int n = records.size();

        double totalReturn = (last.nav() - initialNav) / initialNav;
        double benchReturn = (last.benchmarkNav() - 1.0);

        // 年化 — 按实际交易日数（records 只含交易日）
        double years = Math.max(n / 252.0, 0.1);
        double annReturn = Math.pow(1 + totalReturn, 1 / years) - 1;

        // 期间收益
        double[] returns = new double[n];
        double[] benchReturns = new double[n];
        double prevNav = initialNav;
        double prevBench = 1.0;
        for (int i = 0; i < n; i++) {
            returns[i] = prevNav > 0 ? (records.get(i).nav() - prevNav) / prevNav : 0;
            prevNav = records.get(i).nav();
            benchReturns[i] = prevBench > 0 ? (records.get(i).benchmarkNav() - prevBench) / prevBench : 0;
            prevBench = records.get(i).benchmarkNav();
        }

        // 夏普 / Sortino
        double avgRet = Arrays.stream(returns).average().orElse(0);
        double variance = n > 1
            ? Arrays.stream(returns).map(r -> Math.pow(r - avgRet, 2)).sum() / (n - 1)
            : 0;
        double stdRet = Math.sqrt(variance);
        double annualFactor = Math.sqrt(252.0);
        double sharpe = stdRet > 0 ? (avgRet * 252 - riskFreeRate) / (stdRet * annualFactor) : 0;

        double downVar = n > 1
            ? Arrays.stream(returns).filter(r -> r < 0).map(r -> Math.pow(r, 2)).sum() / (n - 1)
            : 0;
        double downStd = Math.sqrt(downVar);
        double sortino = downStd > 0 ? (avgRet * 252 - riskFreeRate) / (downStd * annualFactor) : 0;

        // 最大回撤（高水位法）
        double peak = initialNav, maxDd = 0;
        for (var r : records) {
            if (r.nav() > peak) peak = r.nav();
            double dd = (peak - r.nav()) / peak;
            if (dd > maxDd) maxDd = dd;
        }

        // Calmar
        double calmar = maxDd > 0 ? annReturn / maxDd : 0;

        // Alpha — 实际 β（CAPM）
        double benchAnnReturn = Math.pow(1 + benchReturn, 1 / years) - 1;
        double beta = computeBeta(returns, benchReturns);
        double alpha = annReturn - (riskFreeRate + (benchAnnReturn - riskFreeRate) * beta);

        // 信息比率 / 跟踪误差（empyrical 语义: 超额 = 组合 − 基准, 未做 β 调整）
        double trackingError = trackingError(returns, benchReturns);
        double excessAnn = (avgRet - Arrays.stream(benchReturns).average().orElse(0)) * 252;
        double informationRatio = trackingError > 0 ? excessAnn / trackingError : 0;

        // 按笔交易统计（TradeAnalyzer 口径）— 从 exitFills 反推实现盈亏
        var tradeStats = computeTradeStats(records);

        return new BacktestMetrics(
            Math.round(totalReturn * 10000) / 10000.0,
            Math.round(annReturn * 10000) / 10000.0,
            Math.round(benchReturn * 10000) / 10000.0,
            Math.round(alpha * 10000) / 10000.0,
            Math.round(sharpe * 100) / 100.0,
            Math.round(sortino * 100) / 100.0,
            Math.round(maxDd * 10000) / 10000.0,
            Math.round(calmar * 100) / 100.0,
            Math.round(tradeStats.winRate() * 1000) / 1000.0,
            Math.round(tradeStats.profitFactor() * 100) / 100.0,
            Math.round(tradeStats.avgHoldingDays() * 100) / 100.0,
            Math.round(informationRatio * 100) / 100.0,
            Math.round(trackingError * 1000) / 1000.0,
            n,
            tradeStats.totalTrades());
    }

    // ═══════════════════════════════════════════════════════════════
    // 按笔交易统计
    // ═══════════════════════════════════════════════════════════════

    private record TradeStats(int totalTrades, double winRate, double profitFactor,
                              double avgHoldingDays) {}

    /**
     * 交易统计 — 统一复用 {@link BacktestResult#collectTrades} 的逐笔明细聚合
     * （修复：旧实现与 collectTrades 各维护一套"成本/股数/入场日"状态，两遍处理
     * 结构 + Enter 不处理导致两处口径漂移；现指标与明细必然一致）。
     */
    private static TradeStats computeTradeStats(List<DailyRecord> records) {
        var trades = BacktestResult.collectTrades(records, 0);
        int exits = trades.size();
        double winSum = 0, lossSum = 0;
        int wins = 0;
        double holdingDaysSum = 0;
        for (var t : trades) {
            double pnl = ((Number) t.get("pnl")).doubleValue();
            if (pnl >= 0) { wins++; winSum += pnl; } else { lossSum += -pnl; }
            holdingDaysSum += ((Number) t.get("holdingDays")).doubleValue();
        }
        double winRate = exits > 0 ? (double) wins / exits : 0;
        double profitFactor = lossSum > 0 ? winSum / lossSum : (winSum > 0 ? 99.99 : 0);
        double avgHolding = exits > 0 ? holdingDaysSum / exits : 0;
        return new TradeStats(exits, winRate, profitFactor, avgHolding);
    }

    // ═══════════════════════════════════════════════════════════════
    // 统计工具
    // ═══════════════════════════════════════════════════════════════

    /**
     * 实际 β = Cov(Rp, Rb) / Var(Rb) — 不足 2 个样本点时退化到 1.0。
     */
    public static double computeBeta(double[] portfolioReturns, double[] benchmarkReturns) {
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

    /** 年化跟踪误差 = std(Rp − Rb) × √252。 */
    public static double trackingError(double[] portfolioReturns, double[] benchmarkReturns) {
        int n = Math.min(portfolioReturns.length, benchmarkReturns.length);
        if (n < 2) return 0;
        double[] excess = new double[n];
        for (int i = 0; i < n; i++) excess[i] = portfolioReturns[i] - benchmarkReturns[i];
        double mean = Arrays.stream(excess).average().orElse(0);
        double var = Arrays.stream(excess).map(e -> Math.pow(e - mean, 2)).sum() / (n - 1);
        return Math.sqrt(var) * Math.sqrt(252.0);
    }
}
