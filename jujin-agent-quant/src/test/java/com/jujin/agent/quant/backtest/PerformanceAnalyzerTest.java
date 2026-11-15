package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.AdjustType;
import com.jujin.agent.quant.contract.EntryMode;
import com.jujin.agent.quant.contract.ExitReason;
import com.jujin.agent.quant.backtest.trade.Order;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.quant.contract.Position;

/**
 * {@link PerformanceAnalyzer} 按笔交易统计单测 — ADD 成本重算、Exit/REDUCE 盈亏、
 * 按笔胜率/盈亏比/平均持有（此前仅经引擎区间断言间接覆盖）。
 */
class PerformanceAnalyzerTest {

    private static final LocalDate D1 = LocalDate.of(2025, 6, 2);

    private BacktestConfig config() {
        return new BacktestConfig(D1, D1.plusDays(10), 1_000_000,
            BacktestConfig.DEFAULT_STAMP_TAX, BacktestConfig.DEFAULT_COMMISSION,
            BacktestConfig.DEFAULT_SLIPPAGE, BacktestConfig.DEFAULT_BENCHMARK,
            BacktestConfig.DEFAULT_MIN_COMMISSION, BacktestConfig.DEFAULT_TRANSFER_FEE, java.util.Map.of());
    }

    private static DailyRecord day(LocalDate d, double nav, double bench, List<Position> pos,
                                   List<Order> orders, Map<String, PortfolioManager.ExitFill> fills) {
        return new DailyRecord(d, nav, bench, nav - 0, 0, 0, pos, orders, fills);
    }

    @Test
    void addThenExit_recomputesAvgCostAndPnl() {
        // day1: 买入 1000 股 @10
        // day2: ADD 500 股 @11 → avgCost = (10*1000 + 11*500)/1500 = 10.333
        // day3: 全卖 @12 → pnl = (12 - 10.333)*1500 = 2500
        var p1 = new Position("000001", "A", "", 1000, 10.0, D1, D1.plusDays(1), 10.0);
        var p2 = new Position("000001", "A", "", 1500, 10.3333, D1, D1.plusDays(1), 11.0);

        var records = List.of(
            day(D1, 1_010_000, 1.0, List.of(p1),
                List.of(new Order.Enter("000001", "A", EntryMode.FULL, 1000, 10.0, "")),
                Map.of("000001", new PortfolioManager.ExitFill("000001", "A", 1000, 10.0))),
            day(D1.plusDays(1), 1_016_500, 1.0, List.of(p2),
                List.of(new Order.Adjust("000001", AdjustType.ADD, 0.5, "")),
                Map.of("000001", new PortfolioManager.ExitFill("000001", "A", 500, 11.0))),
            day(D1.plusDays(2), 1_018_500, 1.0, List.of(),
                List.of(new Order.Exit("000001", ExitReason.TAKE_PROFIT, "")),
                Map.of("000001", new PortfolioManager.ExitFill("000001", "A", 1500, 12.0)))
        );

        var metrics = new PerformanceAnalyzer().compute(config(), records);

        assertEquals(1, metrics.totalTrades(), "一笔全额退出");
        assertEquals(1.0, metrics.winRate(), 0.001, "盈利退出");
        assertEquals(99.99, metrics.profitFactor(), 0.01, "无亏损 → 封顶");
        assertEquals(2.0, metrics.avgHoldingDays(), 0.001, "持有 2 天");
    }

    @Test
    void reducePartialThenExit_countsTwoLegs() {
        // day1: 买入 1000 @10; day2: REDUCE 300 @9 → 亏损; day3: 全卖 700 @12 → 盈利
        var p1 = new Position("000001", "A", "", 1000, 10.0, D1, D1.plusDays(1), 10.0);
        var p2 = new Position("000001", "A", "", 700, 10.0, D1, D1.plusDays(1), 9.0);

        var records = List.of(
            day(D1, 1_010_000, 1.0, List.of(p1),
                List.of(new Order.Enter("000001", "A", EntryMode.FULL, 1000, 10.0, "")),
                Map.of("000001", new PortfolioManager.ExitFill("000001", "A", 1000, 10.0))),
            day(D1.plusDays(1), 1_002_700, 1.0, List.of(p2),
                List.of(new Order.Adjust("000001", AdjustType.REDUCE, 0.3, "")),
                Map.of("000001", new PortfolioManager.ExitFill("000001", "A", -300, 9.0))),
            day(D1.plusDays(2), 1_011_100, 1.0, List.of(),
                List.of(new Order.Exit("000001", ExitReason.TAKE_PROFIT, "")),
                Map.of("000001", new PortfolioManager.ExitFill("000001", "A", 700, 12.0)))
        );

        var metrics = new PerformanceAnalyzer().compute(config(), records);

        assertEquals(2, metrics.totalTrades(), "REDUCE + Exit 两笔");
        assertEquals(0.5, metrics.winRate(), 0.001, "一笔亏一笔赚");
        // profitFactor = 1400 / 300 = 4.667
        assertEquals(4.667, metrics.profitFactor(), 0.01);
    }

    @Test
    void emptyRecords_returnsEmptyMetrics() {
        var metrics = new PerformanceAnalyzer().compute(config(), List.of());
        assertEquals(BacktestMetrics.EMPTY, metrics);
    }
}
