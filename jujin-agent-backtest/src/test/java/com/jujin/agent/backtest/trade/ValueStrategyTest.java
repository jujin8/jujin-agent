package com.jujin.agent.backtest.trade;

import com.jujin.agent.backtest.*;
import com.jujin.agent.data.Market;
import com.jujin.agent.strategy.StockScore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link ValueStrategy} 单元测试 — 验证入场出场信号、三档加仓、RS 加速度择时。
 */
class ValueStrategyTest {

    private static final LocalDate DATE = LocalDate.of(2025, 6, 2);

    private ValueStrategy strategy;
    private MarketSnapshot snapshot;
    private List<StockScore> ranked;

    @BeforeEach
    void setUp() {
        strategy = new ValueStrategy();

        snapshot = new MarketSnapshot(
            DATE, Market.CN,
            Map.of("000001", 10.0, "000002", 20.0, "000003", 30.0),
            Map.of(), Map.of(),
            0, 0, 50, 0.05, 1, null, null);

        ranked = List.of(
            new StockScore("000001", "平安银行", "银行", 50, 60, 50, 50, 70, 50, 50, 65, 10),
            new StockScore("000002", "万科", "地产", 50, 50, 50, 50, 60, 50, 50, 60, 10),
            new StockScore("000003", "茅台", "白酒", 50, 45, 50, 50, 50, 50, 50, 55, 10)
        );
    }

    @Test
    void enterSignal_valueScoreAndFundamentalAboveThreshold() {
        // 000001: valueScore=70, fundamentalScore=60, valuationScore=65
        // 满足入场: valueScore >= 55, fundamentalScore >= 40, valuationScore >= 55
        var orders = strategy.evaluate(DATE, snapshot, List.of(), 1_000_000, ranked);
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertFalse(enters.isEmpty(), "应输出入场信号");
    }

    @Test
    void noEnter_whenValuationTooLow() {
        // valuationScore=45 < 55
        var lowValRanked = List.of(
            new StockScore("000001", "平安银行", "银行", 50, 60, 50, 50, 70, 50, 50, 45, 10)
        );
        var orders = strategy.evaluate(DATE, snapshot, List.of(), 1_000_000, lowValRanked);
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertTrue(enters.isEmpty(), "估值过低不应入场");
    }

    @Test
    void exitOnTakeProfit() {
        // 先建一个浮盈 +60% 的持仓
        var pos = List.of(new Position("000001", "平安银行", "", 1000, 10.0,
            DATE.minusDays(10), DATE.minusDays(9), // availableDate 在 DATE 之前
            16.0));  // currentPrice=16, returnPct=60%

        // 需要持仓在 ranked 中（出入场分析用）
        // 排名中要有该持仓股票
        var orders = strategy.evaluate(DATE, snapshot, pos, 1_000_000,
            List.of(new StockScore("000001", "平安银行", "银行", 50, 60, 50, 50, 70, 50, 50, 65, 10)));

        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "浮盈 60% 应触发止盈");
        assertEquals(ExitReason.TAKE_PROFIT, ((Order.Exit) exits.get(0)).reason());
    }

    @Test
    void exitOnOvervaluation() {
        var pos = List.of(new Position("000001", "平安银行", "", 1000, 10.0,
            DATE.minusDays(10), DATE.minusDays(9), 15.0));

        // valuationScore=20 < 25 → 估值过高出场
        var orders = strategy.evaluate(DATE, snapshot, pos, 1_000_000,
            List.of(new StockScore("000001", "平安银行", "银行", 50, 60, 50, 50, 70, 50, 50, 20, 10)));

        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "估值过高应触发卖出");
    }

    @Test
    void exitOnFundamentalDeterioration() {
        var pos = List.of(new Position("000001", "平安银行", "", 1000, 10.0,
            DATE.minusDays(10), DATE.minusDays(9), 11.0));

        // fundamentalScore=30 < 40 → 基本面恶化出场
        var orders = strategy.evaluate(DATE, snapshot, pos, 1_000_000,
            List.of(new StockScore("000001", "平安银行", "银行", 50, 30, 50, 50, 70, 50, 50, 65, 10)));

        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "基本面恶化应触发卖出");
    }

    @Test
    void addOnThreeTierDrawdown() {
        // 持仓浮亏 -15%，触发第一档加仓（-10% 阈值）
        var pos = List.of(new Position("000001", "平安银行", "", 1000, 10.0,
            DATE.minusDays(10), DATE.minusDays(9), 8.5));  // returnPct = -15%

        var orders = strategy.evaluate(DATE, snapshot, pos, 1_000_000,
            List.of(new StockScore("000001", "平安银行", "银行", 50, 60, 50, 50, 70, 50, 50, 65, 10)));

        var adjusts = orders.stream().filter(o -> o instanceof Order.Adjust).toList();
        assertFalse(adjusts.isEmpty(), "浮亏应触发加仓");
        assertEquals(AdjustType.ADD, ((Order.Adjust) adjusts.get(0)).type());
    }

    @Test
    void noAddWhenMaxAddCountReached() {
        // 已加仓 3 次，达到 MAX_ADD_COUNT
        var posBuilder = new Position("000001", "平安银行", "", 1000, 10.0,
            DATE.minusDays(10), DATE.minusDays(9), 7.0);
        // 模拟加仓 3 次
        for (int i = 0; i < 3; i++) posBuilder.bumpAddCount();

        var orders = strategy.evaluate(DATE, snapshot, List.of(posBuilder), 1_000_000,
            List.of(new StockScore("000001", "平安银行", "银行", 50, 60, 50, 50, 70, 50, 50, 65, 10)));

        var adjusts = orders.stream().filter(o -> o instanceof Order.Adjust).toList();
        assertTrue(adjusts.isEmpty(), "三档加满后不应再加仓");
    }

    @Test
    void timingPolicy_controlsMaxHoldings() {
        // 择时分 = 70 → contrarian 策略 targetCount≈3
        var bullSnapshot = new MarketSnapshot(
            DATE, Market.CN,
            Map.of("000001", 10.0, "000002", 20.0, "000003", 30.0, "000004", 40.0),
            Map.of(), Map.of(),
            0, 0, 70, 0.05, 1, null, null);

        var manyRanked = List.of(
            new StockScore("000001", "A", "", 50, 60, 50, 50, 70, 50, 50, 65, 10),
            new StockScore("000002", "B", "", 50, 60, 50, 50, 68, 50, 50, 63, 10),
            new StockScore("000003", "C", "", 50, 60, 50, 50, 66, 50, 50, 61, 10),
            new StockScore("000004", "D", "", 50, 60, 50, 50, 64, 50, 50, 60, 10)
        );

        var orders = strategy.evaluate(DATE, bullSnapshot, List.of(), 1_000_000, manyRanked);
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertFalse(enters.isEmpty(), "高择时分应有入场");
        assertTrue(enters.size() <= 3, "contrarian 常态最多 3 只");
    }
}
