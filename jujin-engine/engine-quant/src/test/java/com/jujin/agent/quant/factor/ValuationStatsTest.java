package com.jujin.agent.quant.factor;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ValuationStatsTest {

    @Test
    void positiveDropsNullZeroAndNegativeValues() {
        var values = ValuationStats.positive(java.util.Arrays.asList(
            new BigDecimal("12.5"), null, BigDecimal.ZERO, new BigDecimal("-3"),
            new BigDecimal("8")));

        assertEquals(List.of(12.5, 8.0), values);
        assertTrue(ValuationStats.positive(null).isEmpty());
    }

    @Test
    void medianHandlesOddEvenAndEmptySamples() {
        assertEquals(2.0, ValuationStats.median(List.of(3.0, 1.0, 2.0)), 1e-9);
        assertEquals(2.5, ValuationStats.median(List.of(4.0, 1.0, 2.0, 3.0)), 1e-9);
        assertNull(ValuationStats.median(List.of()));
        assertNull(ValuationStats.median(null));
    }

    @Test
    void percentileRankCountsValuesAtOrBelowLatest() {
        var values = List.of(1.0, 2.0, 3.0);

        assertEquals(2.0 / 3, ValuationStats.percentileRank(values, new BigDecimal("2")), 1e-9);
        assertEquals(1.0, ValuationStats.percentileRank(values, new BigDecimal("99")), 1e-9);
    }

    @Test
    void percentileRankIsUnavailableWithoutPositiveLatestOrSamples() {
        assertNull(ValuationStats.percentileRank(List.of(1.0), BigDecimal.ZERO));
        assertNull(ValuationStats.percentileRank(List.of(1.0), new BigDecimal("-2")));
        assertNull(ValuationStats.percentileRank(List.of(1.0), null));
        assertNull(ValuationStats.percentileRank(List.of(), new BigDecimal("1")));
        assertNull(ValuationStats.percentileRank(null, new BigDecimal("1")));
    }

    @Test
    void rangeReturnsMinAndMax() {
        assertEquals(new ValuationStats.Range(1.0, 9.0),
            ValuationStats.range(List.of(4.0, 1.0, 9.0, 3.0)));
        assertNull(ValuationStats.range(List.of()));
        assertNull(ValuationStats.range(null));
    }
}
