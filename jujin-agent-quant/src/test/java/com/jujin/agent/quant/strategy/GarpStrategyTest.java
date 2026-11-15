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
import com.jujin.agent.quant.contract.ExitReason;
import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.agent.quant.backtest.trade.RiskManager;

/**
 * {@link GarpStrategy} 单元测试 — 走生产链路（assess + RiskManager）验证
 * 入场/出场信号、月度审视替换、止盈/时间止损、永不空仓。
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
            0, 0, 50, 0.05, 1, 0.0, null);

        ranked = List.of(
            score("000001", "成长A", 50, 65),
            score("000002", "成长B", 50, 60),
            score("000003", "价值C", 50, 30));
    }

    private DateContext ctx(MarketSnapshot snap, List<Position> pos, List<StockScore> r) {
        return new DateContext(DATE, snap, pos, 1_000_000, r, java.util.Map.of());
    }

    @Test
    void enterSignal_garpScoreAboveGate() {
        // 000001: garpScore=65 ≥ 35 → 应入场
        var orders = run(strategy, ctx(snapshot, List.of(), ranked));
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertFalse(enters.isEmpty(), "GARP 分足够应入场");
        assertEquals("000001", ((Order.Enter) enters.get(0)).code());
    }

    @Test
    void noEnter_whenGarpBelowGate() {
        var lowGarp = List.of(score("000003", "价值C", 50, 30));
        var orders = run(strategy, ctx(snapshot, List.of(), lowGarp));
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertTrue(enters.isEmpty(), "GARP 分不足不应入场");
    }

    @Test
    void takeProfit_triggered() {
        // 浮盈 +40% ≥ takeProfit(30%) → 止盈（优先于阶梯止盈）
        var pos = List.of(new Position("000001", "成长A", "", 1000, 10.0,
            DATE.minusDays(100), DATE.minusDays(99), 14.0));

        var orders = run(strategy, ctx(snapshot, pos, ranked));
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertEquals(1, exits.size(), "止盈日应恰好一个退出单（阶梯止盈让位）");
        assertEquals(ExitReason.TAKE_PROFIT, ((Order.Exit) exits.get(0)).reason());
    }

    @Test
    void timeStop_triggered() {
        // 持仓 300 天 ≈ 200+ 交易日，远超 maxHoldingDays(150)
        var pos = List.of(new Position("000001", "成长A", "", 1000, 10.0,
            DATE.minusDays(300), DATE.minusDays(299), 11.0));

        var orders = run(strategy, ctx(snapshot, pos, ranked));
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "持仓超 150 天应触发时间止损");
        assertEquals(ExitReason.TIME_STOP, ((Order.Exit) exits.get(0)).reason());
    }

    @Test
    void signalReversal_triggered() {
        var pos = List.of(new Position("000001", "成长A", "", 1000, 10.0,
            DATE.minusDays(100), DATE.minusDays(99), 9.0));
        var lowScoreRanked = List.of(score("000001", "成长A", 50, 20));

        var orders = run(strategy, ctx(snapshot, pos, lowScoreRanked));
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "评分跌破 35 应触发信号反转出场");
    }

    @Test
    void roadmapExit() {
        var pos = List.of(new Position("000001", "成长A", "", 1000, 10.0,
            DATE.minusDays(100), DATE.minusDays(99), 11.0));
        var roadmapRanked = List.of(new StockScore("000001", "成长A", "",
            50, 50, 50, 50, 50, 50, 65, 50, 50, 5, 50, 50, 50, 0, 0, 0, 0));

        var orders = run(strategy, ctx(snapshot, pos, roadmapRanked));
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
            0, 0, 15, 0.30, 0, 0.0, null);

        var orders = run(strategy, ctx(bearSnapshot, List.of(), ranked));
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertFalse(enters.isEmpty(), "GARP 永不空仓，熊市也应入场");
    }

    @Test
    void minHolding_checkNotBlocked() {
        // 持仓 100 天远大于 minHoldingDays(45) → 评分跌破应出场
        var pos = List.of(new Position("000001", "成长A", "", 1000, 10.0,
            DATE.minusDays(100), DATE.minusDays(99), 8.0));
        var lowScoreRanked = List.of(score("000001", "成长A", 50, 20));

        var orders = run(strategy, ctx(snapshot, pos, lowScoreRanked));
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "评分跌破且持仓超 minHoldingDays 应触发信号反转出场");
    }
}
