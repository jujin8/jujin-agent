package com.jujin.agent.quant.portfolio;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PortfolioValuationTest {

    private static final Holding HOLDING =
        new Holding("600519", "贵州茅台", 100, new BigDecimal("10"));

    @Test
    void usesQuotedPriceForMarketValueAndPnl() {
        var valuation = PortfolioValuation.value(List.of(HOLDING),
            code -> new BigDecimal("12"), new BigDecimal("800"));

        var p = valuation.positions().get(0);
        assertEquals(new BigDecimal("12"), p.price());
        assertEquals(0, new BigDecimal("1200").compareTo(p.marketValue()));
        assertEquals(0, new BigDecimal("200").compareTo(p.pnl()));
        assertEquals(0.6, p.weight(), 1e-9, "1200 / (1200 + 800)");
        assertFalse(p.estimated());
        assertEquals(0, new BigDecimal("2000").compareTo(valuation.totalValue()));
        assertTrue(valuation.estimatedCodes().isEmpty());
    }

    @Test
    void missingOrNonPositiveQuoteFallsBackToCostBasis() {
        var missing = PortfolioValuation.value(List.of(HOLDING),
            code -> null, BigDecimal.ZERO);
        assertEquals(new BigDecimal("10"), missing.positions().get(0).price());
        assertTrue(missing.positions().get(0).estimated());
        assertEquals(List.of("600519"), missing.estimatedCodes());

        var zero = PortfolioValuation.value(List.of(HOLDING),
            code -> BigDecimal.ZERO, BigDecimal.ZERO);
        assertTrue(zero.positions().get(0).estimated());
    }

    @Test
    void missingCostBasisAndQuoteValuesAtZero() {
        var holding = new Holding("000001", "甲", 100, null);
        var valuation = PortfolioValuation.value(List.of(holding),
            code -> null, BigDecimal.ZERO);

        var p = valuation.positions().get(0);
        assertEquals(BigDecimal.ZERO, p.price());
        assertEquals(BigDecimal.ZERO, p.marketValue());
        assertEquals(BigDecimal.ZERO, p.pnl());
        assertEquals(0.0, p.weight(), 1e-9);
        assertTrue(p.estimated());
    }

    @Test
    void totalValueIncludesCashEvenWhenNegative() {
        var valuation = PortfolioValuation.value(List.of(HOLDING),
            code -> new BigDecimal("10"), new BigDecimal("-100"));

        assertEquals(0, new BigDecimal("900").compareTo(valuation.totalValue()));
        assertEquals(new BigDecimal("-100"), valuation.cash());
    }

    @Test
    void weightsUseTotalAssetsAsDenominator() {
        var second = new Holding("000002", "乙", 100, new BigDecimal("10"));
        var prices = Map.of("600519", new BigDecimal("10"), "000002", new BigDecimal("20"));
        var valuation = PortfolioValuation.value(List.of(HOLDING, second),
            prices::get, new BigDecimal("1000"));

        assertEquals(0.25, valuation.positions().get(0).weight(), 1e-9);
        assertEquals(0.5, valuation.positions().get(1).weight(), 1e-9);
    }
}
