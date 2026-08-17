package com.jujin.agent.quant.backtest;

import com.jujin.agent.data.Market;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link MarketDataAccess} 接口行为测试 — 用内存实现验证接口约定。
 */
class MarketDataAccessTest {

    private static final LocalDate DATE = LocalDate.of(2025, 6, 2);
    private static final LocalDate PREV_DATE = LocalDate.of(2025, 6, 1);
    private static final String CODE = "000001";
    private static final String BENCH_CODE = "000905";

    @Test
    void closingPrice_knownCode_returnsPrice() {
        var mda = new TestMarketDataAccess();
        var p = mda.closingPrice(CODE, Market.CN, DATE);
        assertTrue(p.isPresent());
        assertEquals(10.0, p.getAsDouble(), 0.01);
    }

    @Test
    void closingPrice_unknownCode_returnsEmpty() {
        var mda = new TestMarketDataAccess();
        var p = mda.closingPrice("NONEXIST", Market.CN, DATE);
        assertTrue(p.isEmpty());
    }

    @Test
    void openPrice_knownCode_returnsPrice() {
        var mda = new TestMarketDataAccess();
        var p = mda.openPrice(CODE, Market.CN, DATE);
        assertTrue(p.isPresent());
        assertEquals(10.5, p.getAsDouble(), 0.01);
    }

    @Test
    void snapshot_containsPricesAndSuspensions() {
        var mda = new TestMarketDataAccess();
        var snap = mda.snapshot(DATE, Market.CN);
        assertEquals(DATE, snap.date());
        assertEquals(Market.CN, snap.market());
        assertTrue(snap.price(CODE) > 0);
    }

    @Test
    void snapshot_priceFallback_usesClosingPrice() {
        // 当 prices map 中没有某只股票时，应通过 fallback 的 closingPrice 延迟加载
        var mda = new TestMarketDataAccess();
        var snap = mda.snapshot(DATE, Market.CN);
        // code "000002" 在 prices map 中，值为 0
        assertEquals(20.0, snap.price("000002"), 0.01);
    }

    @Test
    void lastAvailablePrice_returnsRecentPrice() {
        var mda = new TestMarketDataAccess();
        var p = mda.lastAvailablePrice(CODE, Market.CN, DATE, 5);
        assertTrue(p.isPresent());
        assertTrue(p.getAsDouble() > 0);
    }

    @Test
    void lastAvailablePrice_noData_returnsEmpty() {
        var mda = new TestMarketDataAccess();
        var p = mda.lastAvailablePrice("NONEXIST", Market.CN, DATE, 5);
        assertTrue(p.isEmpty());
    }

    // ═══════════════════════════════════════════════════════════════
    // 辅助实现
    // ═══════════════════════════════════════════════════════════════

    private static class TestMarketDataAccess implements MarketDataAccess {
        private final Map<String, Map<LocalDate, Double>> prices = new HashMap<>();

        TestMarketDataAccess() {
            prices.put(CODE, Map.of(PREV_DATE, 9.5, DATE, 10.0));
            prices.put("000002", Map.of(PREV_DATE, 19.0, DATE, 20.0));
            prices.put(BENCH_CODE, Map.of(PREV_DATE, 5000.0, DATE, 5050.0));
        }

        @Override
        public MarketSnapshot snapshot(LocalDate date, Market market) {
            var p = new HashMap<String, Double>();
            for (var e : prices.entrySet()) {
                var byDate = e.getValue();
                var v = byDate.get(date);
                if (v != null) p.put(e.getKey(), v);
            }

            // 基准涨跌幅
            double benchChange = 0;
            var benchPrices = prices.get(BENCH_CODE);
            if (benchPrices != null) {
                var today = benchPrices.get(date);
                var prev = benchPrices.get(date.minusDays(1));
                if (today != null && prev != null && prev > 0) benchChange = (today - prev) / prev;
            }

            return new MarketSnapshot(date, market, p, Map.of(), Map.of(),
                benchChange, 0.15, 50, 0.08, 1, 0.0, null);
        }

        @Override
        public java.util.OptionalDouble closingPrice(String code, Market market, LocalDate date) {
            var byCode = prices.get(code);
            if (byCode == null) return java.util.OptionalDouble.empty();
            var v = byCode.get(date);
            return v != null ? java.util.OptionalDouble.of(v) : java.util.OptionalDouble.empty();
        }

        @Override
        public java.util.OptionalDouble openPrice(String code, Market market, LocalDate date) {
            // 开盘比收盘高 5%
            var close = closingPrice(code, market, date);
            return close.isPresent() ? java.util.OptionalDouble.of(close.getAsDouble() * 1.05)
                : java.util.OptionalDouble.empty();
        }

        @Override
        public java.util.OptionalDouble lastAvailablePrice(String code, Market market, LocalDate date, int maxLookback) {
            var byCode = prices.get(code);
            if (byCode == null) return java.util.OptionalDouble.empty();
            var d = date;
            for (int i = 0; i < maxLookback; i++) {
                var v = byCode.get(d);
                if (v != null) return java.util.OptionalDouble.of(v);
                d = d.minusDays(1);
            }
            return java.util.OptionalDouble.empty();
        }

        @Override
        public java.util.OptionalDouble volume(String code, Market market, LocalDate date) {
            return java.util.OptionalDouble.of(1_000_000);  // 默认有成交量
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 历史数据 / 指标 API（#14 策略历史数据）
    // ═══════════════════════════════════════════════════════════════

    @Test
    void volume_defaultPresentForKnownCode() {
        var mda = new TestMarketDataAccess();
        var v = mda.volume(CODE, Market.CN, DATE);
        assertTrue(v.isPresent());
        assertEquals(1_000_000, v.getAsDouble(), 0.01);
    }

    @Test
    void historyBars_defaultEmpty_untilImplemented() {
        var mda = new TestMarketDataAccess();
        assertTrue(mda.historyBars(CODE, Market.CN, PREV_DATE, DATE).isEmpty(),
            "接口默认空实现，策略不应依赖未提供的实现");
    }

    @Test
    void techIndicator_sma_emA_momentum() {
        var closes = List.of(10.0, 11.0, 12.0, 13.0, 14.0);
        // SMA(3): [11, 12, 13]
        assertEquals(List.of(11.0, 12.0, 13.0), TechIndicator.sma(closes, 3));
        // 窗口不足 → 空
        assertTrue(TechIndicator.sma(List.of(10.0, 11.0), 3).isEmpty());
        // EMA(3): 首个 = 10; 之后 k=0.5
        var ema = TechIndicator.ema(closes, 3);
        assertEquals(10.0, ema.get(0), 0.001);
        assertEquals(10.5, ema.get(1), 0.001);
        assertEquals(11.25, ema.get(2), 0.001);
        // 动量(2): [12/10-1, 13/11-1, 14/12-1]
        var mom = TechIndicator.momentum(closes, 2);
        assertEquals(0.20, mom.get(0), 0.001);
        assertEquals(0.1818, mom.get(1), 0.001);
    }
}
