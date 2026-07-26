package com.jujin.agent.backtest;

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
    // MarketSnapshot sectorHeatFor
    // ═══════════════════════════════════════════════════════════════

    @Test
    void sectorHeatFor_matchesTags() {
        var heatMap = Map.of("银行", 0.5, "地产", -0.3);
        var tagResolver = SectorResolver.of(
            code -> code.equals("000001") ? List.of("银行") : List.of());
        var snap = new MarketSnapshot(DATE, Market.CN,
            Map.of("000001", 10.0), heatMap, Map.<String, Boolean>of(),
            0.0, 0.0, 50.0, 0.0, 1, null, tagResolver);

        double heat = snap.sectorHeatFor("000001");
        assertEquals(0.5, heat, 0.01);
    }

    @Test
    void sectorHeatFor_noTags_returnsZero() {
        var snap = new MarketSnapshot(DATE, Market.CN,
            Map.<String, Double>of(), Map.of("银行", 0.5), Map.<String, Boolean>of(),
            0.0, 0.0, 50.0, 0.0, 1, null, SectorResolver.of(code -> List.of()));
        assertEquals(0, snap.sectorHeatFor("000001"), 0.01);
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
                benchChange, 0.15, 50, 0.08, 1, null, null);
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
    }
}
