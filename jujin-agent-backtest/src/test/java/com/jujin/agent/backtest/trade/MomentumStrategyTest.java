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
 * {@link MomentumStrategy} 单元测试 — 验证入场/出场信号、止损/止盈、排名坠落、趋势衰减。
 */
class MomentumStrategyTest {

    private static final LocalDate DATE = LocalDate.of(2025, 6, 2);

    private MomentumStrategy strategy;
    private MarketSnapshot bullSnapshot;
    private List<StockScore> ranked;

    @BeforeEach
    void setUp() {
        strategy = new MomentumStrategy();

        // 牛市环境（trendRegime=2），动量入场门槛 58
        bullSnapshot = new MarketSnapshot(
            DATE, Market.CN,
            Map.of("000001", 10.0, "000002", 20.0),
            Map.of(), Map.of(),
            0, 0, 65, 0.05, 2, null, null);

        ranked = List.of(
            new StockScore("000001", "强势股A", "", 50, 50, 50, 50, 50, 70, 50, 50, 10),
            new StockScore("000002", "弱势股B", "", 50, 50, 50, 50, 50, 30, 50, 50, 10)
        );
    }

    @Test
    void enterSignal_momentumAboveGate() {
        // 000001: momentumScore=70 >= 58 → 应入场
        var orders = strategy.evaluate(DATE, bullSnapshot, List.of(), 1_000_000, ranked);
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertFalse(enters.isEmpty(), "动量分足够应入场");
        assertEquals("000001", ((Order.Enter) enters.get(0)).code());
    }

    @Test
    void noEnterInBearMarket() {
        var bearSnapshot = new MarketSnapshot(
            DATE, Market.CN,
            Map.of("000001", 10.0),
            Map.of(), Map.of(),
            0, 0, 30, 0.20, 0, null, null);  // trendRegime=0 熊市

        var orders = strategy.evaluate(DATE, bearSnapshot, List.of(), 1_000_000, ranked);
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertTrue(enters.isEmpty(), "熊市不应入场");
    }

    @Test
    void noEnter_whenMomentumBelowGate() {
        // 000002: momentumScore=30 < 58
        var lowRanked = List.of(
            new StockScore("000002", "弱势股B", "", 50, 50, 50, 50, 50, 30, 50, 50, 10)
        );
        var orders = strategy.evaluate(DATE, bullSnapshot, List.of(), 1_000_000, lowRanked);
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertTrue(enters.isEmpty(), "动量分不足不应入场");
    }

    @Test
    void stopLoss_triggered() {
        // 持仓浮亏 -15%（止损线 -10%）
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 8.5));

        var orders = strategy.evaluate(DATE, bullSnapshot, pos, 1_000_000, ranked);
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "浮亏超 -10% 应触发止损");
        assertEquals(ExitReason.STOP_LOSS, ((Order.Exit) exits.get(0)).reason());
    }

    @Test
    void takeProfit_triggered() {
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 13.0));  // +30% > 25%

        var orders = strategy.evaluate(DATE, bullSnapshot, pos, 1_000_000, ranked);
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "盈利超 +25% 应触发止盈");
        assertEquals(ExitReason.TAKE_PROFIT, ((Order.Exit) exits.get(0)).reason());
    }

    @Test
    void signalReversal_triggered() {
        // 持仓的当前动量分 < signalFloor(30)
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 11.0));

        // 排名中 000001 的 momentumScore=25 < 30
        var lowMomentumRanked = List.of(
            new StockScore("000001", "强势股A", "", 50, 50, 50, 50, 50, 25, 50, 50, 10)
        );
        var orders = strategy.evaluate(DATE, bullSnapshot, pos, 1_000_000, lowMomentumRanked);
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "动量分跌破 30 应信号反转出场");
    }

    @Test
    void rankDecline_triggered() {
        // 持仓排名 300 > rankFloor(200)
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 11.0));

        // 制造 300 只股票的排名，000001 排第 300 位
        var manyRankedBuilder = new java.util.ArrayList<StockScore>();
        for (int i = 0; i < 300; i++) {
            manyRankedBuilder.add(new StockScore("ZZZ" + i, "其他", "", 50, 50, 50, 50, 50, 60, 50, 50, 10));
        }
        manyRankedBuilder.add(new StockScore("000001", "强势股A", "", 50, 50, 50, 50, 50, 60, 50, 50, 10));

        var orders = strategy.evaluate(DATE, bullSnapshot, pos, 1_000_000, manyRankedBuilder);
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "排名 > 200 应触发排名坠落出场");
    }

    @Test
    void confirmDays_fillsFullPosition() {
        // 持仓已有 > confirmDays(3) 天，但 addCount=0（首仓只买了一半）
        var pos = List.of(new Position("000001", "强势股A", "", 500, 10.0,
            DATE.minusDays(10), DATE.minusDays(9), 11.0));

        var orders = strategy.evaluate(DATE, bullSnapshot, pos, 1_000_000, ranked);
        var adjusts = orders.stream().filter(o -> o instanceof Order.Adjust).toList();
        assertFalse(adjusts.isEmpty(), "超过确认期应补满仓位");
        assertEquals(AdjustType.ADD, ((Order.Adjust) adjusts.get(0)).type());
    }
}
