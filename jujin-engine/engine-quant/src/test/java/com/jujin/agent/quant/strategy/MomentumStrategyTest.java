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
import com.jujin.agent.quant.contract.MarketDataAccess;
import com.jujin.agent.quant.contract.DateContext;
import com.jujin.agent.quant.contract.MarketSnapshot;
import com.jujin.agent.quant.contract.Position;
import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.quant.backtest.trade.AdjustType;
import com.jujin.agent.quant.contract.EntryMode;
import com.jujin.agent.quant.contract.ExitReason;
import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.agent.quant.backtest.trade.RiskManager;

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
            0, 0, 65, 0.05, 2, 0.0, null);

        ranked = List.of(
            score("000001", "强势股A", 70, 50),
            score("000002", "弱势股B", 30, 50));
    }

    private DateContext ctx(MarketSnapshot snap, List<StockScore> r) {
        return new DateContext(DATE, snap, List.of(), 1_000_000, r, Map.of());
    }

    private DateContext ctx(MarketSnapshot snap, List<Position> pos, List<StockScore> r) {
        return new DateContext(DATE, snap, pos, 1_000_000, r, Map.of());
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
            0, 0, 30, 0.20, 0, 0.0, null);  // TREND_AWARE else→0

        var orders = run(strategy, ctx(bearSnapshot, ranked));
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertTrue(enters.isEmpty(), "弱趋势 targetCount=0 不应入场");
    }

    @Test
    void weakTrend_reducesHalfPosition() {
        // 择时 0 档（弱趋势）→ 减半仓而非清仓（9dc1324: 弱趋势不再清仓割肉）
        var bearSnapshot = new MarketSnapshot(
            DATE, Market.CN,
            Map.of("000001", 10.0),
            Map.of(), Map.of(),
            0, 0, 30, 0.20, 0, 0.0, null);
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 11.0));

        var orders = run(strategy, ctx(bearSnapshot, pos, ranked));
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertTrue(exits.isEmpty(), "弱趋势不再清仓");
        var reduces = orders.stream()
            .filter(o -> o instanceof Order.Adjust a && a.type() == AdjustType.REDUCE).toList();
        assertEquals(1, reduces.size(), "弱趋势应减半仓");
        assertEquals(0.5, ((Order.Adjust) reduces.get(0)).deltaRatio(), 0.001);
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
        // 显式关闭硬止损 → 浮亏 -15% 不触发硬止损（策略信号反转/审视换股才卖）
        var custom = StrategyParams.TradeParams.builder("momentum")
            .entryGate(44).signalFloor(30).hardStop(false).stopLoss(0.10).build();
        var rm = new RiskManager();
        var strat = new MomentumStrategy(custom, StrategyParams.momentum().timing());
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 8.5));

        var orders = run(strat, ctx(bullSnapshot, pos, ranked), rm, custom);
        var stops = orders.stream()
            .filter(o -> o instanceof Order.Exit x && x.reason() == ExitReason.STOP_LOSS).toList();
        assertTrue(stops.isEmpty(), "关闭硬止损时不应触发 STOP_LOSS");
    }

    @Test
    void peakDrawdown_unifiedExit() {
        // 峰值 +45% → 当前 +12%（回撤 33%）— 统一峰值回撤出场（ccc98b9）：
        // 与移动止盈同构，止损线（10%）先于移动止盈回撤线（12%）触发 → STOP_LOSS
        var rm = new RiskManager();
        rm.state().updatePeak("000001", 0.45);
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 11.2));

        var orders = run(strategy, ctx(bullSnapshot, pos, ranked), rm);
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertFalse(exits.isEmpty(), "峰值回撤超线应统一出场");
        assertEquals(ExitReason.STOP_LOSS, ((Order.Exit) exits.get(0)).reason());
    }

    @Test
    void tieredProfit_reduceAtHundredPercent() {
        // +110% ≥ tier2Gain(0.60) → 减仓 50%（阶梯2；阶梯1 为 30% 档卖 25%）
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 21.0));

        var orders = run(strategy, ctx(bullSnapshot, pos, ranked));
        var adjusts = orders.stream().filter(o -> o instanceof Order.Adjust).toList();
        assertFalse(adjusts.isEmpty(), "翻倍应阶梯止盈");
        assertEquals(AdjustType.REDUCE, ((Order.Adjust) adjusts.get(0)).type());
        assertEquals(0.50, ((Order.Adjust) adjusts.get(0)).deltaRatio(), 0.001);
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
    void rankDecline_noLongerExits() {
        // 排名不再用于出场（ccc98b9: 排名只用于选股）— 排名 300 的盈利仓不触发任何出场
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 11.0));
        var manyRanked = new java.util.ArrayList<StockScore>();
        for (int i = 0; i < 300; i++) {
            manyRanked.add(score("ZZZ" + i, "其他", 60, 50));
        }
        manyRanked.add(score("000001", "强势股A", 60, 50));

        var orders = run(strategy, ctx(bullSnapshot, pos, manyRanked));
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertTrue(exits.isEmpty(), "排名坠落出场已移除 — 盈利仓不应因排名退出");
    }

    @Test
    void rankFloor_noLongerExits() {
        // 排名 601 也不再触发 rankFloor 出场（审视换股只清亏损仓）
        var pos = List.of(new Position("000001", "强势股A", "", 1000, 10.0,
            DATE.minusDays(20), DATE.minusDays(19), 11.0));
        var manyRanked = new java.util.ArrayList<StockScore>();
        for (int i = 0; i < 600; i++) {
            manyRanked.add(score("ZZZ" + i, "其他", 60, 50));
        }
        manyRanked.add(score("000001", "强势股A", 60, 50));

        var orders = run(strategy, ctx(bullSnapshot, pos, manyRanked));
        var exits = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertTrue(exits.isEmpty(), "rankFloor 出场已移除 — 盈利仓不应因排名退出");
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

    @Test
    void chaseFilter_blocksSurgedStock() {
        // 000001 动量分 70 过门槛, 但近 5 日涨幅 30% > chaseFilter(0.25) → 暂缓买入等回踩
        var mda = new MarketDataAccess() {
            @Override public com.jujin.agent.quant.contract.MarketSnapshot snapshot(
                LocalDate d, Market m) { return bullSnapshot; }
            @Override public java.util.OptionalDouble closingPrice(String c, Market m, LocalDate d) {
                return java.util.OptionalDouble.of(10.0);
            }
            @Override public java.util.OptionalDouble openPrice(String c, Market m, LocalDate d) {
                return java.util.OptionalDouble.of(10.0);
            }
            @Override public java.util.OptionalDouble lastAvailablePrice(String c, Market m, LocalDate d, int look) {
                return java.util.OptionalDouble.of(10.0);
            }
            @Override public List<com.jujin.agent.storage.KLineBar> historyBars(
                String c, Market m, LocalDate from, LocalDate to) {
                // 5 根日 K: 10.0 → 13.0 (5日 +30%)
                var bars = new java.util.ArrayList<com.jujin.agent.storage.KLineBar>();
                double p = 10.0;
                for (int i = 0; i <= 5; i++) {
                    final double price = p;
                    final int idx = i;
                    bars.add(new com.jujin.agent.storage.KLineBar() {
                        public LocalDate date() { return DATE.minusDays(5 - idx); }
                        public java.math.BigDecimal open() { return java.math.BigDecimal.valueOf(price); }
                        public java.math.BigDecimal high() { return java.math.BigDecimal.valueOf(price); }
                        public java.math.BigDecimal low() { return java.math.BigDecimal.valueOf(price); }
                        public java.math.BigDecimal close() { return java.math.BigDecimal.valueOf(price); }
                        public long volume() { return 100_000; }
                    });
                    p += 0.6;
                }
                return bars;
            }
        };
        var snap = new MarketSnapshot(DATE, Market.CN, Map.of("000001", 13.0),
            Map.of(), Map.of(), 0, 0, 65, 0.05, 2, 0.0, mda);
        var tpChase = StrategyParams.TradeParams.builder("momentum").chaseFilter(0.25).build();
        var strategyChase = new MomentumStrategy(tpChase, StrategyParams.momentum().timing());
        var orders = run(strategyChase, ctx(snap, ranked), new RiskManager(), tpChase);
        assertFalse(orders.stream().anyMatch(o -> o instanceof Order.Enter),
            "近5日暴涨(30%>25%)的候选应被追高拦截, 不产生买单");
    }

    @Test
    void chaseFilter_allowsNormalStock() {
        // 000001 近 5 日涨幅 8% < 25% → 正常入场
        var mda = new MarketDataAccess() {
            @Override public com.jujin.agent.quant.contract.MarketSnapshot snapshot(
                LocalDate d, Market m) { return bullSnapshot; }
            @Override public java.util.OptionalDouble closingPrice(String c, Market m, LocalDate d) {
                return java.util.OptionalDouble.of(10.8);
            }
            @Override public java.util.OptionalDouble openPrice(String c, Market m, LocalDate d) {
                return java.util.OptionalDouble.of(10.8);
            }
            @Override public java.util.OptionalDouble lastAvailablePrice(String c, Market m, LocalDate d, int look) {
                return java.util.OptionalDouble.of(10.8);
            }
            @Override public List<com.jujin.agent.storage.KLineBar> historyBars(
                String c, Market m, LocalDate from, LocalDate to) {
                var bars = new java.util.ArrayList<com.jujin.agent.storage.KLineBar>();
                double p = 10.0;
                for (int i = 0; i <= 5; i++) {
                    final double price = p;
                    final int idx = i;
                    bars.add(new com.jujin.agent.storage.KLineBar() {
                        public LocalDate date() { return DATE.minusDays(5 - idx); }
                        public java.math.BigDecimal open() { return java.math.BigDecimal.valueOf(price); }
                        public java.math.BigDecimal high() { return java.math.BigDecimal.valueOf(price); }
                        public java.math.BigDecimal low() { return java.math.BigDecimal.valueOf(price); }
                        public java.math.BigDecimal close() { return java.math.BigDecimal.valueOf(price); }
                        public long volume() { return 100_000; }
                    });
                    p += 0.16;
                }
                return bars;
            }
        };
        var snap = new MarketSnapshot(DATE, Market.CN, Map.of("000001", 10.8),
            Map.of(), Map.of(), 0, 0, 65, 0.05, 2, 0.0, mda);
        var tpChase = StrategyParams.TradeParams.builder("momentum").chaseFilter(0.25).build();
        var strategyChase = new MomentumStrategy(tpChase, StrategyParams.momentum().timing());
        var orders = run(strategyChase, ctx(snap, ranked), new RiskManager(), tpChase);
        assertTrue(orders.stream().anyMatch(o -> o instanceof Order.Enter),
            "近5日涨幅8%<25%应正常入场");
    }
}
