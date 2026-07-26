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
 * {@link GarpStrategy} 单元测试 — 验证入场/出场信号、月度审视替换、持仓到期。
 */
class GarpStrategyTest {

    private static final LocalDate DATE = LocalDate.of(2025, 6, 2);

    private GarpStrategy strategy;
    private MarketSnapshot snapshot;
    private List<StockScore> ranked;

    @BeforeEach
    void setUp() {
        strategy = new GarpStrategy();

        snapshot = new MarketSnapshot(
            DATE, Market.CN,
            Map.of("000001", 10.0, "000002", 20.0, "000003", 30.0),
            Map.of(), Map.of(),
            0, 0, 50, 0.05, 1, null, null);

        ranked = List.of(
            new StockScore("000001", "成长A", "", 50, 50, 50, 50, 50, 50, 65, 50, 10),
            new StockScore("000002", "成长B", "", 50, 50, 50, 50, 50, 50, 60, 50, 10),
            new StockScore("000003", "价值C", "", 50, 50, 50, 50, 50, 50, 30, 50, 10)
        );
    }

    @Test
    void enterSignal_garpScoreAboveGate() {
        // 000001: garpScore=65 >= 35 → 应入场
        var orders = strategy.evaluate(DATE, snapshot, List.of(), 1_000_000, ranked);
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertFalse(enters.isEmpty(), "GARP 分足够应入场");
        assertEquals("000001", ((Order.Enter) enters.get(0)).code());
    }

    @Test
    void noEnter_whenGarpBelowGate() {
        // 000003: garpScore=30 < 35
        var lowGarp = List.of(
            new StockScore("000003", "价值C", "", 50, 50, 50, 50, 50, 50, 30, 50, 10)
        );
        var orders = strategy.evaluate(DATE, snapshot, List.of(), 1_000_000, lowGarp);
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertTrue(enters.isEmpty(), "GARP 分不足不应入场");
    }

    @Test
    void takeProfit_triggered() {
        // 浮盈 +40% > takeProfit(30%)
        var pos = List.of(new Position("000001", "成长A", "", 1000, 10.0,
            DATE.minusDays(100), DATE.minusDays(99), 14.0));

        var orders = strategy.evaluate(DATE, snapshot, pos, 1_000_000, ranked);
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "浮盈超 +30% 应触发止盈");
        assertEquals(ExitReason.TAKE_PROFIT, ((Order.Exit) exits.get(0)).reason());
    }

    @Test
    void timeStop_triggered() {
        // 持仓 300 天 ≈ 200+ 交易日，远超 maxHolding(150)
        var pos = List.of(new Position("000001", "成长A", "", 1000, 10.0,
            DATE.minusDays(300), DATE.minusDays(299), 11.0));

        var orders = strategy.evaluate(DATE, snapshot, pos, 1_000_000, ranked);
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "持仓超 150 天应触发时间止损");
        assertEquals(ExitReason.TIME_STOP, ((Order.Exit) exits.get(0)).reason());
    }

    @Test
    void signalReversal_triggered() {
        var pos = List.of(new Position("000001", "成长A", "", 1000, 10.0,
            DATE.minusDays(100), DATE.minusDays(99), 9.0));

        // garpScore=20 < scoreFloor(25)
        var lowScoreRanked = List.of(
            new StockScore("000001", "成长A", "", 50, 50, 50, 50, 50, 50, 20, 50, 10)
        );
        var orders = strategy.evaluate(DATE, snapshot, pos, 1_000_000, lowScoreRanked);
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "评分跌破 35 应触发信号反转出场");
    }

    @Test
    void roadmapExit() {
        var pos = List.of(new Position("000001", "成长A", "", 1000, 10.0,
            DATE.minusDays(100), DATE.minusDays(99), 11.0));

        // roadmapStage=5 < 10 → 出货期强制离场
        var roadmapRanked = List.of(
            new StockScore("000001", "成长A", "", 50, 50, 50, 50, 50, 50, 65, 50, 5)
        );
        var orders = strategy.evaluate(DATE, snapshot, pos, 1_000_000, roadmapRanked);
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "路线图出货期应强制离场");
    }

    @Test
    void timingPolicy_neverGoesEmpty() {
        // NEUTRAL 择时保底 3 只
        var bearSnapshot = new MarketSnapshot(
            DATE, Market.CN,
            Map.of("000001", 10.0, "000002", 20.0, "000003", 30.0),
            Map.of(), Map.of(),
            0, 0, 15, 0.30, 0, null, null);

        var orders = strategy.evaluate(DATE, bearSnapshot, List.of(), 1_000_000, ranked);
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertFalse(enters.isEmpty(), "GARP 永不空仓，熊市也应入场");
    }

    @Test
    void minHolding_checkNotBlocked() {
        // 持仓天数远大于 minHolding(45)，exit 路径不应被 minHolding 阻挡
        var pos = List.of(new Position("000001", "成长A", "", 1000, 10.0,
            DATE.minusDays(100), DATE.minusDays(99), 8.0));

        // garpScore=20 < scoreFloor(25) → 应信号反转出场
        var lowScoreRanked = List.of(
            new StockScore("000001", "成长A", "", 50, 50, 50, 50, 50, 50, 20, 50, 10)
        );
        var orders = strategy.evaluate(DATE, snapshot, pos, 1_000_000, lowScoreRanked);
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "评分跌破 35 且持仓超 minHolding 应触发信号反转出场");
    }
}
