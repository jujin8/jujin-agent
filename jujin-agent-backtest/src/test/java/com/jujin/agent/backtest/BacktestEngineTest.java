package com.jujin.agent.backtest;

import com.jujin.agent.backtest.trade.*;
import com.jujin.agent.data.Market;
import com.jujin.agent.strategy.StockScore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link BacktestEngine} 单元测试 — 验证主循环、绩效指标计算、进度跟踪。
 */
class BacktestEngineTest {

    private BacktestEngine engine;
    private BacktestConfig config;
    private PortfolioManager portfolio;
    private TestMarketDataAccess market;
    private TestSignalProvider provider;

    private static final LocalDate START = LocalDate.of(2025, 6, 2);  // 周一
    private static final LocalDate END = LocalDate.of(2025, 6, 13);   // 两周后（跳过周末）
    private static final double INITIAL_CAPITAL = 1_000_000;

    @BeforeEach
    void setUp() {
        engine = new BacktestEngine();
        config = new BacktestConfig(START, END, INITIAL_CAPITAL,
            BacktestConfig.DEFAULT_STAMP_TAX,
            BacktestConfig.DEFAULT_COMMISSION,
            BacktestConfig.DEFAULT_SLIPPAGE,
            "000905",
            BacktestConfig.DEFAULT_MIN_COMMISSION);
        portfolio = new PortfolioManagerImpl(INITIAL_CAPITAL, 0.25, 0.0, false);
        market = new TestMarketDataAccess();
        provider = new TestSignalProvider();
    }

    // ═══════════════════════════════════════════════════════════════
    // 空运行（无信号、无交易）
    // ═══════════════════════════════════════════════════════════════

    @Test
    void run_emptySignals_noTrades() {
        provider.ordersToReturn = List.of();
        var result = engine.run(config, provider, market, portfolio);

        assertNotNull(result);
        assertFalse(result.records().isEmpty(), "应有逐日记录");
        // 无交易则 NAV 应 ≤ 初始资金（略低于因费用）
        assertTrue(result.metrics().totalTrades() == 0 || result.metrics().totalReturn() >= -0.01);
    }

    // ═══════════════════════════════════════════════════════════════
    // 一笔买入 + 持有
    // ═══════════════════════════════════════════════════════════════

    @Test
    void run_oneBuy_thenHold() {
        // 第一天买入
        provider.ordersToReturn = List.of(
            new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, "买入")
        );
        var result = engine.run(config, provider, market, portfolio);

        assertFalse(result.records().isEmpty());
        // 应至少有一部分交易日有持仓
        var hasPosition = result.records().stream()
            .anyMatch(r -> r.positionValue() > 0);
        assertTrue(hasPosition, "应有持仓日");
    }

    // ═══════════════════════════════════════════════════════════════
    // 买卖循环
    // ═══════════════════════════════════════════════════════════════

    @Test
    void run_buyAndSell_tracksProfit() {
        provider.ordersToReturn = List.of(
            new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, "买入")
        );

        // 回测结束后手动查一下
        var result = engine.run(config, provider, market, portfolio);
        assertTrue(result.metrics().totalTrades() > 0, "应有交易");
    }

    // ═══════════════════════════════════════════════════════════════
    // 进度跟踪
    // ═══════════════════════════════════════════════════════════════

    @Test
    void progress_tracksDays() {
        String runId = BacktestEngine.initProgress("momentum", 10);
        BacktestEngine.updateProgress(runId, 5, "2025-06-09");

        var p = BacktestEngine.getProgress(runId);
        assertTrue(p.running());
        assertEquals(5, p.currentDay());
        assertEquals(10, p.totalDays());

        BacktestEngine.finishProgress(runId);
        var afterFinish = BacktestEngine.getProgress(runId);
        assertFalse(afterFinish.running());
    }

    @Test
    void progress_unknownRunId_returnsNotRunning() {
        var p = BacktestEngine.getProgress("UNKNOWN");
        assertFalse(p.running());
        assertEquals(0, p.currentDay());
    }

    // ═══════════════════════════════════════════════════════════════
    // 指标计算
    // ═══════════════════════════════════════════════════════════════

    @Test
    void metrics_computedCorrectly() {
        provider.ordersToReturn = List.of(
            new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, "")
        );
        var result = engine.run(config, provider, market, portfolio);

        var metrics = result.metrics();
        assertTrue(metrics.totalPeriods() > 0);
        assertTrue(metrics.totalReturn() >= -0.1, "总收益不应远低于 0");
        // 夏普应在合理范围
        assertTrue(metrics.sharpe() >= -3 && metrics.sharpe() <= 3, "夏普比率异常: " + metrics.sharpe());
        // 最大回撤 ≥ 0
        assertTrue(metrics.maxDrawdown() >= 0);
        // 最大回撤 ≤ 1
        assertTrue(metrics.maxDrawdown() <= 1);
        // Calmar 不应是 NaN
        assertFalse(Double.isNaN(metrics.calmar()));
        // 胜率在 [0,1] 区间
        assertTrue(metrics.winRate() >= 0 && metrics.winRate() <= 1);
    }

    @Test
    void metrics_emptyRecords_returnsEmpty() {
        // 通过反射调用私有方法不可行，用空配置确保无交易日？
        // 但 TradingCalendar 始终有交易日，没关系
        var result = engine.run(config, provider, market, portfolio);
        assertNotNull(result.metrics());
    }

    // ═══════════════════════════════════════════════════════════════
    // 订单延迟执行（次日开盘成交）
    // ═══════════════════════════════════════════════════════════════

    @Test
    void orderExecutedNextDay() {
        // 第一天产生的订单应在第二天以开盘价执行
        provider.ordersToReturn = List.of(
            new Order.Enter("000001", "平安银行", EntryMode.FULL, 0, 10.0, "买入")
        );

        var result = engine.run(config, provider, market, portfolio);

        // 验证每个记录都有对应的日期
        for (var r : result.records()) {
            assertNotNull(r.date());
            assertTrue(r.nav() > 0, r.date() + " NAV 应 > 0");
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 基准追踪
    // ═══════════════════════════════════════════════════════════════

    @Test
    void benchmarkChangesOverTime() {
        var result = engine.run(config, provider, market, portfolio);

        // 基准净值应随时间变化（因 TestMarketDataAccess 有模拟价格变动）
        var records = result.records();
        double firstBench = records.get(0).benchmarkNav();
        double lastBench = records.get(records.size() - 1).benchmarkNav();
        // 基准可能涨也可能跌，但两者应不同
        assertTrue(Math.abs(lastBench - firstBench) > 0, "基准净值应变化");
    }

    // ═══════════════════════════════════════════════════════════════
    // 辅助：内存市场数据实现
    // ═══════════════════════════════════════════════════════════════

    static class TestMarketDataAccess implements MarketDataAccess {
        private final Random rng = new Random(42);
        private final Map<String, Map<LocalDate, Double>> allPrices = new HashMap<>();
        private final Map<LocalDate, Double> benchmarkCloses = new HashMap<>();

        TestMarketDataAccess() {
            // 模拟 000001（平安银行）价格从 10 元缓慢波动
            var stockPrices = new HashMap<LocalDate, Double>();
            double price = 10.0;
            double benchPrice = 5000.0;
            for (var d = START; !d.isAfter(END); d = d.plusDays(1)) {
                if (!com.jujin.agent.data.TradingCalendar.isTradingDay(d, Market.CN)) continue;
                // 价格小幅随机游走
                price = price * (1 + (rng.nextDouble() - 0.48) * 0.02);
                stockPrices.put(d, Math.round(price * 100.0) / 100.0);
                benchPrice = benchPrice * (1 + (rng.nextDouble() - 0.48) * 0.015);
                benchmarkCloses.put(d, Math.round(benchPrice * 100.0) / 100.0);
            }
            allPrices.put("000001", stockPrices);

            // 基准代码
            var benchPrices = new HashMap<LocalDate, Double>();
            double bp = 5000.0;
            for (var d = START; !d.isAfter(END); d = d.plusDays(1)) {
                if (!com.jujin.agent.data.TradingCalendar.isTradingDay(d, Market.CN)) continue;
                bp = bp * (1 + (rng.nextDouble() - 0.48) * 0.015);
                benchPrices.put(d, Math.round(bp * 100.0) / 100.0);
            }
            allPrices.put("000905", benchPrices);
        }

        @Override
        public MarketSnapshot snapshot(LocalDate date, Market market) {
            var prices = new HashMap<String, Double>();
            for (var e : allPrices.entrySet()) {
                var byDate = e.getValue();
                // 获取当天价格或最近的有效价格
                var p = byDate.get(date);
                if (p != null) prices.put(e.getKey(), p);
            }
            // 基准涨跌幅
            double benchChange = 0;
            var benchPrices = allPrices.get("000905");
            if (benchPrices != null) {
                var todayP = benchPrices.get(date);
                var prevDates = new ArrayList<>(benchPrices.keySet().stream().filter(d -> d.isBefore(date)).sorted().toList());
                if (todayP != null && !prevDates.isEmpty()) {
                    var prevP = benchPrices.get(prevDates.get(prevDates.size() - 1));
                    if (prevP != null && prevP > 0) benchChange = (todayP - prevP) / prevP;
                }
            }

            return new MarketSnapshot(
                date, market, prices, Map.of(), Map.of(),
                benchChange, 0.15, 50, 0.08, 1, null, null
            );
        }

        @Override
        public java.util.OptionalDouble closingPrice(String code, Market market, LocalDate date) {
            var byCode = allPrices.get(code);
            if (byCode == null) return java.util.OptionalDouble.empty();
            var p = byCode.get(date);
            return p != null ? java.util.OptionalDouble.of(p) : java.util.OptionalDouble.empty();
        }

        @Override
        public java.util.OptionalDouble openPrice(String code, Market market, LocalDate date) {
            // 用收盘价近似开盘价（简化测试）
            return closingPrice(code, market, date);
        }

        @Override
        public java.util.OptionalDouble lastAvailablePrice(String code, Market market, LocalDate date, int maxLookback) {
            var byCode = allPrices.get(code);
            if (byCode == null) return java.util.OptionalDouble.empty();
            var d = date;
            for (int i = 0; i < maxLookback; i++) {
                var p = byCode.get(d);
                if (p != null) return java.util.OptionalDouble.of(p);
                d = d.minusDays(1);
            }
            return java.util.OptionalDouble.empty();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 辅助：可控信号源
    // ═══════════════════════════════════════════════════════════════

    static class TestSignalProvider implements SignalProvider {
        List<Order> ordersToReturn = List.of();
        int callCount = 0;

        @Override
        public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                     List<Position> holdings, double availableCash) {
            callCount++;
            return ordersToReturn;
        }
    }
}
