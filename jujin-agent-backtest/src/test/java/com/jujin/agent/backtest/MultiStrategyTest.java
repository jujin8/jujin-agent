package com.jujin.agent.backtest;

import com.jujin.agent.backtest.trade.*;
import com.jujin.agent.strategy.StrategyDef;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link MultiStrategyConfig} + {@link MultiStrategySignalProvider} 测试。
 */
class MultiStrategyTest {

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
        assertEquals(0.5, cfg.weightOf(StrategyDef.GARP), 0.01);
        assertEquals(0.2, cfg.weightOf(StrategyDef.MOMENTUM), 0.01);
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

        var orders = provider.evaluate(null, null, List.of(), 1_000_000);

        // 去重后应只有 1 条卖出（重复被过滤）
        var sells = orders.stream().filter(o -> o instanceof Order.Exit).toList();
        assertEquals(1, sells.size(), "重复的卖出订单应去重");
    }

    // ═══════════════════════════════════════════════════════════════
    // 辅助策略
    // ═══════════════════════════════════════════════════════════════

    private static class TestSellingStrategy implements TradingStrategy {
        @Override public StrategyDef definition() { return StrategyDef.VALUE; }
        @Override
        public List<Order> evaluate(java.time.LocalDate date, MarketSnapshot snapshot,
                                     List<Position> holdings, double availableCash,
                                     List<com.jujin.agent.strategy.StockScore> todayRanked) {
            return List.of(new Order.Exit("000001", ExitReason.STOP_LOSS, "test"));
        }
    }

    private static class TestHoldingStrategy implements TradingStrategy {
        @Override public StrategyDef definition() { return StrategyDef.GARP; }
        @Override
        public List<Order> evaluate(java.time.LocalDate date, MarketSnapshot snapshot,
                                     List<Position> holdings, double availableCash,
                                     List<com.jujin.agent.strategy.StockScore> todayRanked) {
            return List.of(new Order.Exit("000001", ExitReason.SIGNAL_REVERSAL, "test"));
        }
    }
}
