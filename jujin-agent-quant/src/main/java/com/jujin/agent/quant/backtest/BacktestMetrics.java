package com.jujin.agent.quant.backtest;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 回测绩效指标（pyfolio/empyrical 口径对齐）。
 *
 * <p>口径说明:
 * <ul>
 *   <li>年化基于实际交易日数（records.size()/252），日收益序列仅含交易日</li>
 *   <li>夏普 = (年化日收益均值 − 无风险) / 年化波动率</li>
 *   <li>IR = 年化超额基准收益 / 跟踪误差（empyrical 语义，区别于 alpha 的 β 调整）</li>
 *   <li>winRate 按交易笔（TradeAnalyzer 口径）：正收益退出笔数 / 总退出笔数</li>
 *   <li>profitFactor = 盈利笔和 / |亏损笔和|（∞ 当无亏损 → 以 99.99 封顶表示）</li>
 * </ul>
 */
public record BacktestMetrics(
    double totalReturn,         // 累计收益
    double annualizedReturn,    // 年化收益（按交易日）
    double benchmarkReturn,     // 基准累计收益
    double alpha,               // 超额收益（CAPM β 调整）
    double sharpe,              // 夏普比率
    double sortino,             // Sortino 比率（下行风险调整）
    double maxDrawdown,         // 最大回撤
    double calmar,              // Calmar 比率 = 年化/最大回撤
    double winRate,             // 按笔胜率（正收益退出/总退出）
    double profitFactor,        // 盈亏比
    double avgHoldingDays,      // 平均持有天数（按退出笔）
    double informationRatio,    // 信息比率（年化超额/跟踪误差）
    double trackingError,       // 跟踪误差（年化）
    int    totalPeriods,        // 总期数（交易日）
    int    totalTrades          // 总交易笔数（退出笔数）
) {
    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("totalReturn", round4(totalReturn));
        m.put("annualizedReturn", round4(annualizedReturn));
        m.put("benchmarkReturn", round4(benchmarkReturn));
        m.put("alpha", round4(alpha));
        m.put("sharpe", round2(sharpe));
        m.put("sortino", round2(sortino));
        m.put("maxDrawdown", round4(maxDrawdown));
        m.put("calmar", round2(calmar));
        m.put("winRate", round3(winRate));
        m.put("profitFactor", round2(profitFactor));
        m.put("avgHoldingDays", round2(avgHoldingDays));
        m.put("informationRatio", round2(informationRatio));
        m.put("trackingError", round3(trackingError));
        m.put("totalPeriods", totalPeriods);
        m.put("totalTrades", totalTrades);
        return m;
    }

    private static double round4(double v) { return Math.round(v * 10000) / 10000.0; }
    private static double round3(double v) { return Math.round(v * 1000) / 1000.0; }
    private static double round2(double v) { return Math.round(v * 100) / 100.0; }

    public static final BacktestMetrics EMPTY =
        new BacktestMetrics(0,0,0,0,0,0,0,0,0,0,0,0,0,0,0);
}
