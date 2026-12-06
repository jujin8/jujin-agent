package com.jujin.agent.market.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BarSpecTest {

    @Test
    void seriesKeyIsStableAndDistinguishesRollRules() {
        var openInterest = new BarSpec(BarPeriod.DAY_1, AdjustmentType.FUTURES_BACK,
            new RollSpec(RollRule.OPEN_INTEREST, 0, 1, "SHFE"), "ALL", PriceType.SETTLEMENT);
        var volume = new BarSpec(BarPeriod.DAY_1, AdjustmentType.FUTURES_BACK,
            new RollSpec(RollRule.VOLUME, 0, 1, "SHFE"), "ALL", PriceType.SETTLEMENT);

        assertEquals(openInterest.seriesKey(), new BarSpec(BarPeriod.DAY_1,
            AdjustmentType.FUTURES_BACK,
            new RollSpec(RollRule.OPEN_INTEREST, 0, 1, "SHFE"), "ALL",
            PriceType.SETTLEMENT).seriesKey());
        assertNotEquals(openInterest.seriesKey(), volume.seriesKey());
        assertTrue(openInterest.seriesKey().contains("OPEN_INTEREST"));
    }

    @Test
    void continuousAdjustmentRequiresRollRule() {
        assertThrows(IllegalArgumentException.class, () -> new BarSpec(BarPeriod.DAY_1,
            AdjustmentType.FUTURES_RATIO, RollSpec.none(), "ALL", PriceType.CLOSE));
    }

    @Test
    void defaultsAreExplicit() {
        var spec = BarSpec.dailyClose();
        assertEquals("ALL", spec.session());
        assertEquals(PriceType.CLOSE, spec.priceType());
        assertEquals(AdjustmentType.NONE, spec.adjustmentType());
    }
}
