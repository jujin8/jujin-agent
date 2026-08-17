package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.*;
import com.jujin.agent.data.Market;
import com.jujin.agent.quant.StockScore;
import com.jujin.agent.quant.StrategyDef;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link MultiStrategyConfig} + {@link MultiStrategySignalProvider} 测试。
 */
class MultiStrategyTest {

    private static final LocalDate DATE = LocalDate.of(2025, 6, 2);

    @Test
    void config_conservative_weightSum() {
        var cfg = MultiStrategyConfig.conservative();
        double sum = cfg.allocations().values().stream().mapToDouble(d -> d).sum();
        assertEquals(1.0, sum, 0.01, "权重之和应为 1.0");
        assertTrue(cfg.weightOf(StrategyDef.VALUE) > cfg.weightOf(StrategyDef.GARP));
        assertTrue(cfg.weightOf(StrategyDef.GARP) > cfg.weightOf(StrategyDef.MOMENTUM));
    }

    @Test
    void config_aggressive_weightSum() {
        var cfg = MultiStrategyConfig.aggressive();
        double sum = cfg.allocations().values().stream().mapToDouble(d -> d).sum();
        assertEquals(1.0, sum, 0.01);
        assertTrue(cfg.weightOf(StrategyDef.MOMENTUM) > cfg.weightOf(StrategyDef.VALUE));
    }

    @Test
    void config_balanced_isGarpHeavy() {
        var cfg = MultiStrategyConfig.balanced();
        assertEquals(0.3, cfg.weightOf(StrategyDef.VALUE), 0.01);
        assertEquals(0.3, cfg.weightOf(StrategyDef.GARP), 0.01);
        assertEquals(0.2, cfg.weightOf(StrategyDef.MOMENTUM), 0.01);
        assertEquals(0.2, cfg.weightOf(StrategyDef.AIGU), 0.01);
    }

    @Test
    void config_custom_normalizes() {
        var cfg = MultiStrategyConfig.of(StrategyDef.VALUE, 2, StrategyDef.GARP, 2, StrategyDef.MOMENTUM, 1);
        assertEquals(0.4, cfg.weightOf(StrategyDef.VALUE), 0.01);
        assertEquals(0.4, cfg.weightOf(StrategyDef.GARP), 0.01);
        assertEquals(0.2, cfg.weightOf(StrategyDef.MOMENTUM), 0.01);
    }

    @Test
    void signalProvider_sellOverridesAll() {
        var cfg = MultiStrategyConfig.of(StrategyDef.VALUE, 1, StrategyDef.GARP, 1, StrategyDef.MOMENTUM, 1);

        // 两个策略都生成卖出 000001 的订单
        var sellStrategy = new TestSellingStrategy();
        var holdStrategy = new TestHoldingStrategy();

        var provider = new MultiStrategySignalProvider(cfg,
            Map.of(StrategyDef.VALUE, sellStrategy, StrategyDef.GARP, holdStrategy),
            Map.of());  // no scoring needed for this test

        var snapshot = new MarketSnapshot(DATE, Market.CN, Map.of(), Map.of(), Map.of(),
            0, 0, 50, 0.05, 1, 0.0, null);
        var pos = List.of(new Position("000001", "测试股", "", 1000, 10.0,
            DATE.minusDays(5), DATE.minusDays(4), 10.0));

        var orders = provider.evaluate(DATE, snapshot, pos, 1_000_000);

        // 去重后应只有 1 条卖出（重复被过滤）
        var sells = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertEquals(1, sells.size(), "重复的卖出订单应去重");
    }

    @Test
    void realStrategies_produceOrdersViaAssess() {
        // 集成测试: 真实 Momentum + Value 策略经 assess + 共享 RiskManager 产生订单
        var cfg = MultiStrategyConfig.of(StrategyDef.MOMENTUM, 1, StrategyDef.VALUE, 1, StrategyDef.GARP, 0);

        var snapshot = new MarketSnapshot(
            DATE, Market.CN,
            Map.of("000001", 10.0, "000002", 20.0, "000003", 30.0),
            Map.of(), Map.of(),
            0, 0, 65, 0.05, 2, 0.0, null);

        // 000001: 动量 70 / 价值 70 双达标; 000002: 仅动量达标; 000003: 都不达标
        var ranked = List.of(
            new StockScore("000001", "双达标", "", 50, 60, 50, 50, 70, 70, 50, 50, 65, 10, 50, 50, 50),
            new StockScore("000002", "仅动量", "", 50, 50, 50, 50, 50, 65, 50, 50, 55, 10, 50, 50, 50),
            new StockScore("000003", "不达标", "", 50, 45, 50, 50, 45, 30, 50, 50, 45, 10, 50, 50, 50));

        var momentum = new MomentumStrategy();
        var value = new ValueStrategy();
        var strategyMap = Map.<StrategyDef, TradingStrategy>of(
            StrategyDef.MOMENTUM, momentum, StrategyDef.VALUE, value);

        // provider: momentum 通过 FakeProvider 提供评分
        var provider = new MultiStrategySignalProvider(cfg, strategyMap,
            Map.of(StrategyDef.MOMENTUM, fakeProvider(momentum, ranked),
                   StrategyDef.VALUE, fakeProvider(value, ranked)),
            new RiskManager());

        var orders = provider.evaluate(DATE, snapshot, List.of(), 1_000_000);

        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertFalse(enters.isEmpty(), "真实策略应经 assess 产生买入订单");
        // 000001 双策略都提议, 应去重后只进一次
        long dup = enters.stream()
            .filter(o -> o instanceof Order.Enter en && en.code().equals("000001")).count();
        assertEquals(1, dup, "同一股票不应被两个策略重复买入");
    }

    /** 构造一个只提供评分不执行策略评估的 ScoringSignalProvider（复用其评分缓存）。 */
    private static ScoringSignalProvider fakeProvider(TradingStrategy strategy, List<StockScore> ranked) {
        var p = new ScoringSignalProvider(strategy, null, null, null, null, null, null, null) {
            @Override
            public List<com.jujin.agent.quant.StockScore> getScores(LocalDate date) {
                return ranked;
            }
        };
        return p;
    }

    // ═══════════════════════════════════════════════════════════════
    // 辅助策略
    // ═══════════════════════════════════════════════════════════════

    private static class TestSellingStrategy implements TradingStrategy {
        @Override public StrategyDef definition() { return StrategyDef.VALUE; }
        @Override
        public Intent assess(DateContext ctx) {
            var intent = new Intent();
            for (var p : ctx.holdings()) {
                intent.sell(p, ExitReason.STOP_LOSS, "test");
            }
            return intent;
        }
    }

    private static class TestHoldingStrategy implements TradingStrategy {
        @Override public StrategyDef definition() { return StrategyDef.GARP; }
        @Override
        public Intent assess(DateContext ctx) {
            var intent = new Intent();
            for (var p : ctx.holdings()) {
                intent.sell(p, ExitReason.SIGNAL_REVERSAL, "test");
            }
            return intent;
        }
    }
}
