package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.backtest.*;
import com.jujin.agent.storage.Market;
import com.jujin.agent.quant.contract.StockScore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;


import static com.jujin.agent.quant.strategy.StrategyTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.quant.contract.DateContext;
import com.jujin.agent.quant.contract.MarketSnapshot;
import com.jujin.agent.quant.contract.Position;
import com.jujin.agent.quant.backtest.trade.AdjustType;
import com.jujin.agent.quant.contract.EntryMode;
import com.jujin.agent.quant.contract.ExitReason;
import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.agent.quant.backtest.trade.RiskManager;

/**
 * {@link ValueStrategy} 单元测试 — 走生产链路（assess + RiskManager）验证
 * 入场门控、出场信号、三档浮亏加仓、择时仓位。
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
            0, 0, 50, 0.05, 1, 0.0, null);

        // value/fund/valuation + bear/counter/consol 默认 50 (AIGU 门控放行)
        ranked = List.of(
            scoreValue("000001", "平安银行", 70, 60, 65),
            scoreValue("000002", "万科", 60, 50, 60),
            scoreValue("000003", "茅台", 50, 45, 55));
    }

    private DateContext ctx(MarketSnapshot snap, List<Position> pos, List<StockScore> r) {
        return new DateContext(DATE, snap, pos, 1_000_000, r, java.util.Map.of());
    }

    @Test
    void enterSignal_valueScoreAndFundamentalAboveThreshold() {
        // 000001: valueScore=70 ≥ 55, fundamentalScore=60 ≥ 40, valuationScore=65 ≥ 55
        var orders = run(strategy, ctx(snapshot, List.of(), ranked));
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertFalse(enters.isEmpty(), "应输出入场信号");
        assertEquals(EntryMode.SCALING, ((Order.Enter) enters.get(0)).mode(), "价值默认 SCALING 建仓");
    }

    @Test
    void noEnter_whenValuationTooLow() {
        // VALUATION_FLOOR=45 — 估值 40 < 45 → 拒绝入场
        var lowValRanked = List.of(scoreValue("000001", "平安银行", 70, 60, 40));
        var orders = run(strategy, ctx(snapshot, List.of(), lowValRanked));
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertTrue(enters.isEmpty(), "估值过低不应入场");
    }

    @Test
    void noEnter_whenAiguBearStrikeHigh() {
        // bearStrike=75 > 60 → 空头发力中, 暂缓入场
        var bearRanked = List.of(new StockScore("000001", "平安银行", "银行",
            50, 60, 50, 50, 70, 50, 50, 50, 65, 10, 75, 50, 50, 0, 0, 0, 0));
        var orders = run(strategy, ctx(snapshot, List.of(), bearRanked));
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertTrue(enters.isEmpty(), "AIGU 空头杀伤高不应入场");
    }

    @Test
    void exitOnTakeProfit() {
        // 浮盈 +60% ≥ takeProfit(50%) → 策略止盈卖出（优先于阶梯止盈）
        var pos = List.of(new Position("000001", "平安银行", "", 1000, 10.0,
            DATE.minusDays(10), DATE.minusDays(9), 16.0));

        var orders = run(strategy, ctx(snapshot, pos, ranked));
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertEquals(1, exits.size(), "止盈日应恰好一个退出单（阶梯止盈让位）");
        assertEquals(ExitReason.TAKE_PROFIT, ((Order.Exit) exits.get(0)).reason());
    }

    @Test
    void exitOnOvervaluation() {
        var pos = List.of(new Position("000001", "平安银行", "", 1000, 10.0,
            DATE.minusDays(10), DATE.minusDays(9), 15.0));
        var overVal = List.of(scoreValue("000001", "平安银行", 70, 60, 20));

        var orders = run(strategy, ctx(snapshot, pos, overVal));
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "估值过高应触发卖出");
    }

    @Test
    void exitOnFundamentalDeterioration() {
        var pos = List.of(new Position("000001", "平安银行", "", 1000, 10.0,
            DATE.minusDays(10), DATE.minusDays(9), 11.0));
        var badFund = List.of(scoreValue("000001", "平安银行", 70, 30, 65));

        var orders = run(strategy, ctx(snapshot, pos, badFund));
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "基本面恶化应触发卖出");
    }

    @Test
    void addOnThreeTierDrawdown() {
        // 浮亏 -15% 触发第 1 档（-10%）：底仓 1 万股 × 2 倍 → ADD
        var pos = List.of(new Position("000001", "平安银行", "", 1000, 10.0,
            DATE.minusDays(10), DATE.minusDays(9), 8.5));

        var orders = run(strategy, ctx(snapshot, pos, ranked));
        var adjusts = orders.stream().filter(o -> o instanceof Order.Adjust).toList();
        assertFalse(adjusts.isEmpty(), "浮亏应触发加仓");
        assertEquals(AdjustType.ADD, ((Order.Adjust) adjusts.get(0)).type());
    }

    @Test
    void noAddWhenMaxAddCountReached() {
        var posBuilder = new Position("000001", "平安银行", "", 1000, 10.0,
            DATE.minusDays(10), DATE.minusDays(9), 7.0);
        for (int i = 0; i < 3; i++) posBuilder.bumpAddCount();

        var orders = run(strategy, ctx(snapshot, List.of(posBuilder), ranked));
        var adjusts = orders.stream().filter(o -> o instanceof Order.Adjust).toList();
        assertTrue(adjusts.isEmpty(), "三档加满后不应再加仓");
    }

    @Test
    void timingPolicy_controlsMaxHoldings() {
        // 择时分 70 → contrarian 常态 3 只
        var bullSnapshot = new MarketSnapshot(
            DATE, Market.CN,
            Map.of("000001", 10.0, "000002", 20.0, "000003", 30.0, "000004", 40.0),
            Map.of(), Map.of(),
            0, 0, 70, 0.05, 1, 0.0, null);
        var manyRanked = List.of(
            scoreValue("000001", "A", 70, 60, 65),
            scoreValue("000002", "B", 68, 60, 63),
            scoreValue("000003", "C", 66, 60, 61),
            scoreValue("000004", "D", 64, 60, 60));

        var orders = run(strategy, ctx(bullSnapshot, List.of(), manyRanked));
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertFalse(enters.isEmpty(), "高择时分应有入场");
        assertTrue(enters.size() <= 3, "contrarian 常态最多 3 只");
    }
}
