package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.EntryMode;
import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.agent.data.Market;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link WalkForwardRunner} 测试 — 验证滚动窗口、训练窗参数选择、IS/OOS 指标。
 */
class WalkForwardRunnerTest {

    private static final LocalDate START = LocalDate.of(2025, 1, 2);
    private static final LocalDate END = LocalDate.of(2025, 6, 30);

    @Test
    void picksBestParamOnTrain_andEvaluatesOutOfSample() {
        // 股价持续上涨的市场: 买入(参数≥50) 必赚, 不买(参数=0) 收益为 0
        var market = new RisingMarket();
        var factory = (WalkForwardRunner.ProviderFactory) pv -> new ParamSignalProvider(pv >= 50);
        var runner = new WalkForwardRunner();
        // 真实资金（standard() 归一化资金 1.0 买不起 1 手 100 股）
        var config = new BacktestConfig(START, END, 1_000_000,
            BacktestConfig.DEFAULT_STAMP_TAX, BacktestConfig.DEFAULT_COMMISSION,
            BacktestConfig.DEFAULT_SLIPPAGE, BacktestConfig.DEFAULT_BENCHMARK,
            BacktestConfig.DEFAULT_MIN_COMMISSION, BacktestConfig.DEFAULT_TRANSFER_FEE);

        var result = runner.run("test", new double[]{0, 50, 100}, factory,
            config, 60, 30, market);

        assertFalse(result.folds().isEmpty(), "应有至少一个折叠");
        assertTrue(result.oosSharpeMean() > 0, "样本外应正收益");
        // 训练窗应选出"买入"参数（0 收益为 0, 50/100 相同 → 取先出现的 50）
        assertEquals(50, result.folds().get(0).bestParam(), 0.01);
        assertTrue(result.paramStability() >= 0 && result.paramStability() <= 1);
        assertTrue(result.decay() >= -5, "衰减率应在合理范围");
        assertFalse(result.toJson().isEmpty());
    }

    @Test
    void tooShortRange_yieldsNoFolds() {
        var market = new RisingMarket();
        var runner = new WalkForwardRunner();
        var config = BacktestConfig.standard(START, START.plusDays(10));

        var result = runner.run("test", new double[]{1}, pv -> new ParamSignalProvider(true),
            config, 60, 30, market);

        assertTrue(result.folds().isEmpty(), "窗口不足不应产生折叠");
        assertEquals(1, result.paramStability(), 0.01);
    }

    // ═══════════════════════════════════════════════════════════════

    /** 线性上涨市场 — 单只股票 100→200，基准同向。 */
    static class RisingMarket implements MarketDataAccess {
        private final Map<LocalDate, Double> prices = new HashMap<>();

        RisingMarket() {
            double p = 100;
            for (var d = START; !d.isAfter(END); d = d.plusDays(1)) {
                if (!com.jujin.agent.data.TradingCalendar.isTradingDay(d, Market.CN)) continue;
                prices.put(d, p);
                p += 0.5;
            }
        }

        @Override public MarketSnapshot snapshot(LocalDate date, Market market) {
            var p = Map.of("000001", prices.getOrDefault(date, 100.0));
            return new MarketSnapshot(date, market, p, Map.of(), Map.of(),
                0, 0.15, 50, 0.05, 1, 0.0, null);
        }
        @Override public java.util.OptionalDouble closingPrice(String code, Market market, LocalDate date) {
            return prices.containsKey(date) ? java.util.OptionalDouble.of(prices.get(date))
                : java.util.OptionalDouble.empty();
        }
        @Override public java.util.OptionalDouble openPrice(String code, Market market, LocalDate date) {
            return closingPrice(code, market, date);
        }
        @Override public java.util.OptionalDouble lastAvailablePrice(String code, Market market, LocalDate date, int maxLookback) {
            var d = date;
            for (int i = 0; i < maxLookback; i++) {
                if (prices.containsKey(d)) return java.util.OptionalDouble.of(prices.get(d));
                d = d.minusDays(1);
            }
            return java.util.OptionalDouble.empty();
        }
    }

    /** 参数化信号源: enabled=true 则第一天全仓买入 000001。 */
    static class ParamSignalProvider implements SignalProvider {
        private final boolean enabled;
        private final AtomicBoolean bought = new AtomicBoolean(false);
        ParamSignalProvider(boolean enabled) { this.enabled = enabled; }

        @Override
        public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                     List<Position> holdings, double availableCash) {
            if (enabled && bought.compareAndSet(false, true) && holdings.isEmpty()) {
                return List.of(new Order.Enter("000001", "涨股", EntryMode.FULL, 0,
                    snapshot.price("000001"), "param-test"));
            }
            return List.of();
        }
    }
}
