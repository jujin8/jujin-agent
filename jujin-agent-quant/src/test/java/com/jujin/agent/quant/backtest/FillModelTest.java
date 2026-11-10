package com.jujin.agent.quant.backtest;

import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.quant.contract.MarketSnapshot;
import com.jujin.agent.quant.contract.MarketDataAccess;

/**
 * {@link FillModel} 单元测试 — 验证成交价格模型。
 */
class FillModelTest {

    private static final LocalDate DATE = LocalDate.of(2025, 6, 2);
    private static final String CODE = "000001";

    private final TestMarketDataAccess market = new TestMarketDataAccess();

    @Test
    void nextOpen_returnsOpenPrice() {
        double price = FillModel.nextOpen().fillPrice(CODE, DATE, Market.CN, market);
        assertEquals(10.5, price, 0.01, "应返回开盘价");
    }

    @Test
    void nextOpen_noOpenPrice_returnsNegative() {
        double price = FillModel.nextOpen().fillPrice("NONEXIST", DATE, Market.CN, market);
        assertTrue(price <= 0, "无开盘价应返回 ≤0");
    }

    @Test
    void sameDayClose_returnsClosePrice() {
        double price = FillModel.sameDayClose().fillPrice(CODE, DATE, Market.CN, market);
        assertEquals(10.0, price, 0.01, "应返回收盘价");
    }

    @Test
    void sameDayClose_noClosePrice_returnsNegative() {
        double price = FillModel.sameDayClose().fillPrice("NONEXIST", DATE, Market.CN, market);
        assertTrue(price <= 0, "无收盘价应返回 ≤0");
    }

    @Test
    void bothModels_independent() {
        var open = FillModel.nextOpen();
        var close = FillModel.sameDayClose();
        double openPrice = open.fillPrice(CODE, DATE, Market.CN, market);
        double closePrice = close.fillPrice(CODE, DATE, Market.CN, market);
        // 开盘价和收盘价可以不同
        assertNotEquals(openPrice, closePrice, "开盘价和收盘价应不同");
    }

    @Test
    void vwap_usesOhlcAverage() {
        // highPrice=10.5(退化到open), lowPrice=10.0(退化到close)
        // VWAP = (10.5 + 10.5 + 10.0 + 10.0) / 4 = 10.25
        double price = FillModel.vwap().fillPrice(CODE, DATE, Market.CN, market);
        assertEquals(10.25, price, 0.01, "VWAP 应返回 OHLC 均值");
    }

    @Test
    void vwap_noData_returnsNegative() {
        double price = FillModel.vwap().fillPrice("NONEXIST", DATE, Market.CN, market);
        assertTrue(price <= 0, "无数据应返回 ≤0");
    }

    @Test
    void twap_usesMidpoint() {
        // TWAP = (10.5 + 10.0) / 2 = 10.25
        double price = FillModel.twap().fillPrice(CODE, DATE, Market.CN, market);
        assertEquals(10.25, price, 0.01, "TWAP 应返回开盘收盘均值");
    }

    @Test
    void twap_noData_returnsNegative() {
        double price = FillModel.twap().fillPrice("NONEXIST", DATE, Market.CN, market);
        assertTrue(price <= 0, "无数据应返回 ≤0");
    }

    @Test
    void vwap_usesHighLowWhenAvailable() {
        // 自定义 MarketDataAccess，返回明确的高开低收
        var ohlcMarket = new TestMarketDataAccess() {
            @Override
            public java.util.OptionalDouble highPrice(String code, Market market, LocalDate date) {
                return "000001".equals(code) ? java.util.OptionalDouble.of(11.0) : java.util.OptionalDouble.empty();
            }
            @Override
            public java.util.OptionalDouble lowPrice(String code, Market market, LocalDate date) {
                return "000001".equals(code) ? java.util.OptionalDouble.of(9.5) : java.util.OptionalDouble.empty();
            }
        };
        // VWAP = (10.5 + 11.0 + 9.5 + 10.0) / 4 = 41.0 / 4 = 10.25
        double price = FillModel.vwap().fillPrice(CODE, DATE, Market.CN, ohlcMarket);
        assertEquals(10.25, price, 0.01, "VWAP 应使用实际高开低收");
    }

    // ═══════════════════════════════════════════════════════════════
    // 辅助实现
    // ═══════════════════════════════════════════════════════════════

    private static class TestMarketDataAccess implements MarketDataAccess {
        @Override
        public MarketSnapshot snapshot(LocalDate date, Market market) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.OptionalDouble closingPrice(String code, Market market, LocalDate date) {
            if ("000001".equals(code)) return java.util.OptionalDouble.of(10.0);
            return java.util.OptionalDouble.empty();
        }

        @Override
        public java.util.OptionalDouble openPrice(String code, Market market, LocalDate date) {
            if ("000001".equals(code)) return java.util.OptionalDouble.of(10.5);
            return java.util.OptionalDouble.empty();
        }

        @Override
        public java.util.OptionalDouble lastAvailablePrice(String code, Market market, LocalDate date, int maxLookback) {
            return closingPrice(code, market, date);
        }
    }
}
