package com.jujin.agent.quant.precompute;

import com.jujin.agent.storage.KLineBar;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 流动性阈值：成交额迁移到「万元」后，阈值 1000 与旧口径 10,000,000 元**语义等价**。
 */
class StockFactorCalculatorLiquidityTest {

    private static List<KLineBar> bars(LocalDate asOf, double amountWan) {
        var out = new ArrayList<KLineBar>();
        for (int i = 20; i >= 1; i--) {
            var d = asOf.minusDays(i);
            out.add(bar(d, amountWan));
        }
        return out;
    }

    private static KLineBar bar(LocalDate d, double amountWan) {
        return new KLineBar() {
            @Override public LocalDate date() { return d; }
            @Override public BigDecimal open() { return BigDecimal.TEN; }
            @Override public BigDecimal high() { return BigDecimal.valueOf(11); }
            @Override public BigDecimal low() { return BigDecimal.valueOf(9); }
            @Override public BigDecimal close() { return BigDecimal.TEN; }
            @Override public long volume() { return 100; }
            @Override public BigDecimal amount() { return BigDecimal.valueOf(amountWan); }
        };
    }

    @Test
    void thousandWanIsTheLiquidityBoundary() {
        var asOf = LocalDate.of(2024, 6, 28);
        assertTrue(StockFactorCalculator.isLiquid(asOf, bars(asOf, 1_001)),
            "均值 1001 万元 > 1000 万 → 流动");
        assertFalse(StockFactorCalculator.isLiquid(asOf, bars(asOf, 999)),
            "均值 999 万元 < 1000 万 → 不流动");
        assertFalse(StockFactorCalculator.isLiquid(asOf, bars(asOf, 100)),
            "旧口径 100 元级不可能通过（防单位错位）");
    }
}
