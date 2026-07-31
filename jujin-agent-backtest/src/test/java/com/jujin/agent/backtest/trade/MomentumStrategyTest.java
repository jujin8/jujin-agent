package com.jujin.agent.backtest.trade;

import com.jujin.agent.backtest.*;
import com.jujin.agent.data.Market;
import com.jujin.agent.strategy.StockScore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static com.jujin.agent.backtest.trade.StrategyTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link MomentumStrategy} 单元测试 — 走生产链路（assess + RiskManager）验证
 * 入场门控（entryGate/Kelly/板块补正）、出场信号、确认期满仓、择时仓位。
 */
class MomentumStrategyTest {

    private static final LocalDate DATE = LocalDate.of(2025, 6, 2);

    private MomentumStrategy strategy;
    private MarketSnapshot bullSnapshot;
    private List<StockScore> ranked;

    @BeforeEach
    void setUp() {
        strategy = new MomentumStrategy();

        // 牛市环境（timingScore=65 → TREND_AWARE targetCount=5），动量入场门槛 44
        bullSnapshot = new MarketSnapshot(
            DATE, Market.CN,
            Map.of("000001", 10.0, "000002", 20.0),
            Map.of(), Map.of(),
            0, 0, 65, 0.05, 2, null);

        ranked = List.of(
            score("000001", "强势股A", 70, 50),
            score("000002", "弱势股B", 30, 50));
    }

    private DateContext ctx(MarketSnapshot snap, List<StockScore> r) {
        return new DateContext(DATE, snap, List.of(), 1_000_000, r);
    }

    private DateContext ctx(MarketSnapshot snap, List<Position> pos, List<StockScore> r) {
        return new DateContext(DATE, snap, pos, 1_000_000, r);
    }

    @Test
    void enterSignal_momentumAboveGate() {
        // 000001: momentumScore=70 ≥ 44, Kelly(70)=0.08 ≥ 0.05 → 应入场(SCALING 首仓)
        var orders = run(strategy, ctx(bullSnapshot, ranked));
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertFalse(enters.isEmpty(), "动量分足够应入场");
        assertEquals("000001", ((Order.Enter) enters.get(0)).code());
        assertEquals(EntryMode.SCALING, ((Order.Enter) enters.get(0)).mode(), "首仓应 SCALING 分批");
    }

    @Test
    void noEnterInBearMarket() {
        var bearSnapshot = new MarketSnapshot(
            DATE, Market.CN,
            Map.of("000001", 10.0),
            Map.of(), Map.of(),
            0, 0, 30, 0.20, 0, null);  // TREND_AWARE else→0

        var orders = run(strategy, ctx(bearSnapshot, ranked));
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertTrue(enters.isEmpty(), "弱趋势 targetCount=0 不应入场");
    }

    @Test
    void clearAllWhenTimingZero() {
        var bearSnapshot = new MarketSnapshot(
            DATE, Market.CN,
            Map.of("000001", 10.0),
            Map.of(), Map.of(),
            0, 0, 30, 0.20, 0, null);
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 11.0));

        var orders = run(strategy, ctx(bearSnapshot, pos, ranked));
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "择时 0 档应清仓");
    }

    @Test
    void noEnter_whenMomentumBelowGate() {
        var lowRanked = List.of(score("000002", "弱势股B", 30, 50));
        var orders = run(strategy, ctx(bullSnapshot, lowRanked));
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertTrue(enters.isEmpty(), "动量分 < 44 不应入场（无门槛补位）");
    }

    @Test
    void kellyFilter_blocksMarginalMomentum() {
        // momentum=60 ≥ 44 但 Kelly(60)=0.03 < 0.05 → 正期望不足被滤掉
        var marginalRanked = List.of(score("000004", "边缘股D", 60, 50));
        var orders = run(strategy, ctx(bullSnapshot, marginalRanked));
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertTrue(enters.isEmpty(), "Kelly 过滤应拦截边缘动量分");
    }

    @Test
    void hardStop_triggeredWhenEnabled() {
        // 显式启用硬止损 -10% → 浮亏 -15% 触发全出
        var custom = StrategyParams.TradeParams.builder("momentum")
            .entryGate(44).signalFloor(30).hardStop(true).stopLoss(0.10).build();
        var rm = new RiskManager();
        var strat = new MomentumStrategy(custom, StrategyParams.momentum().timing());
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 8.5));

        var orders = run(strat, ctx(bullSnapshot, pos, ranked), rm, custom);
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "启用硬止损时浮亏应触发");
        assertEquals(ExitReason.STOP_LOSS, ((Order.Exit) exits.get(0)).reason());
    }

    @Test
    void hardStop_disabledByDefault() {
        // 默认参数 hardStop=false → 浮亏 -15% 不触发硬止损（策略信号反转才卖）
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 8.5));

        var orders = run(strategy, ctx(bullSnapshot, pos, ranked));
        var stops = orders.stream()
            .filter(o -> o instanceof Order.Exit x && x.reason() == ExitReason.STOP_LOSS).toList();
        assertTrue(stops.isEmpty(), "默认不应触发硬止损");
    }

    @Test
    void trailingStop_triggered() {
        // 峰值 +45% (≥40% 触发线), 当前 +12% → 回撤 33% ≥ 20% → 全出
        var rm = new RiskManager();
        rm.state().updatePeak("000001", 0.45);
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 11.2));

        var orders = run(strategy, ctx(bullSnapshot, pos, ranked), rm);
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "峰值回撤超线应移动止盈");
        assertEquals(ExitReason.TAKE_PROFIT, ((Order.Exit) exits.get(0)).reason());
    }

    @Test
    void tieredProfit_reduceAtHundredPercent() {
        // +110% ≥ tier1Gain(1.00) → 减仓 30%
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 21.0));

        var orders = run(strategy, ctx(bullSnapshot, pos, ranked));
        var adjusts = orders.stream().filter(o -> o instanceof Order.Adjust).toList();
        assertFalse(adjusts.isEmpty(), "翻倍应阶梯止盈");
        assertEquals(AdjustType.REDUCE, ((Order.Adjust) adjusts.get(0)).type());
        assertEquals(0.30, ((Order.Adjust) adjusts.get(0)).deltaRatio(), 0.001);
    }

    @Test
    void signalReversal_triggered() {
        // 持仓的当前动量分 25 < 30 → 信号反转出场
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 11.0));
        var lowMomentumRanked = List.of(score("000001", "强势股A", 25, 50));

        var orders = run(strategy, ctx(bullSnapshot, pos, lowMomentumRanked));
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "动量分跌破 30 应信号反转出场");
        assertEquals(ExitReason.SIGNAL_REVERSAL, ((Order.Exit) exits.get(0)).reason());
    }

    @Test
    void rankDecline_triggered() {
        // 持仓排名 301 不触发 rankFloor(500)，但 > holdCount×2(=16) → 排名滑落出场
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 11.0));
        var manyRanked = new java.util.ArrayList<StockScore>();
        for (int i = 0; i < 300; i++) {
            manyRanked.add(score("ZZZ" + i, "其他", 60, 50));
        }
        manyRanked.add(score("000001", "强势股A", 60, 50));

        var orders = run(strategy, ctx(bullSnapshot, pos, manyRanked));
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "排名 > holdCount×2 应触发排名坠落出场");
    }

    @Test
    void rankFloor_triggeredAbove500() {
        // 持仓排名 601 > rankFloor(500) → rankFloor 分支真实命中
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 11.0));
        var manyRanked = new java.util.ArrayList<StockScore>();
        for (int i = 0; i < 600; i++) {
            manyRanked.add(score("ZZZ" + i, "其他", 60, 50));
        }
        manyRanked.add(score("000001", "强势股A", 60, 50));

        var orders = run(strategy, ctx(bullSnapshot, pos, manyRanked));
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "排名 > rankFloor(500) 应触发排名坠落出场");
        assertEquals(ExitReason.RANK_DECLINE, ((Order.Exit) exits.get(0)).reason());
    }

    @Test
    void momentumDecay_triggered() {
        // 入场动量 70，当前 30 → 衰减 40 > 30 → 趋势衰减出场
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 11.0));
        var decayRanked = new java.util.ArrayList<StockScore>();
        decayRanked.add(score("000001", "强势股A", 30, 50));

        var rm = new RiskManager();
        var strat = new MomentumStrategy(StrategyParams.momentum().trade(),
            StrategyParams.momentum().timing());
        // 先跑一天记录入场动量（通过 assess 的 buy 分支注入）
        run(strat, ctx(bullSnapshot, List.of(), ranked), rm);
        // 再跑持仓日 — 但 entryMomentum 需要 000001 的入场记录; 用真实两次调用模拟
        var orders = run(strat, ctx(bullSnapshot, pos, decayRanked), rm);
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        // 动量 30 < signalFloor(30)? 30 不 < 30 → 不触发信号反转; 衰减 70-30=40 > 30 → 衰减出场
        boolean decayExit = exits.stream().anyMatch(o -> ((Order.Exit) o).detail().contains("趋势衰减"));
        assertTrue(decayExit, "入场后动量衰减超 30 应趋势衰减出场");
    }

    @Test
    void confirmDays_fillsFullPosition() {
        // 持仓已有 > confirmDays(3) 天且 addCount=0，动量分仍 ≥ 44 → 确认期满仓 ADD
        var pos = List.of(new Position("000001", "强势股A", "", 500, 10.0,
            DATE.minusDays(10), DATE.minusDays(9), 11.0));

        var orders = run(strategy, ctx(bullSnapshot, pos, ranked));
        var adjusts = orders.stream().filter(o -> o instanceof Order.Adjust).toList();
        assertFalse(adjusts.isEmpty(), "超过确认期应补满仓位");
        assertEquals(AdjustType.ADD, ((Order.Adjust) adjusts.get(0)).type());
    }
}
