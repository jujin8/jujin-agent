package com.jujin.agent.quant.factor;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AiguR1PolicyTest {

    @Test
    void noR1Allows() {
        var d = AiguR1Policy.screen(assessment(off(), off(), off()));
        assertEquals(AiguR1Policy.Action.ALLOW, d.action());
        assertFalse(d.blockBuy());
    }

    @Test
    void noAssessmentAllows() {
        assertEquals(AiguR1Policy.Action.ALLOW, AiguR1Policy.screen(null).action());
    }

    @Test
    void r1AloneOnlyWarns() {
        var d = AiguR1Policy.screen(assessment(onR1(), off(), off()));
        assertEquals(AiguR1Policy.Action.WARN, d.action());
        assertFalse(d.blockBuy(), "R1 单独不应硬禁买");
    }

    @Test
    void r1PlusSupplyBlocksBuy() {
        var d = AiguR1Policy.screen(assessment(onR1(), on(), off()));
        assertEquals(AiguR1Policy.Action.NO_BUY, d.action());
        assertTrue(d.blockBuy());
    }

    @Test
    void r1PlusIntradayBlocksBuy() {
        var d = AiguR1Policy.screen(assessment(onR1(), off(), on()));
        assertEquals(AiguR1Policy.Action.NO_BUY, d.action());
        assertTrue(d.blockBuy());
    }

    // ── helpers ────────────────────────────────────────────────

    private static AiguSignals.Signal onR1() {
        return AiguSignals.Signal.active(80, "震荡放量滞涨");
    }

    private static AiguSignals.Signal on() {
        return AiguSignals.Signal.active(70, "确认");
    }

    private static AiguSignals.Signal off() {
        return AiguSignals.Signal.inactive("");
    }

    private static AiguAssessment assessment(AiguSignals.Signal r1,
                                             AiguSignals.Signal supply,
                                             AiguSignals.Signal intraday) {
        var off = off();
        return new AiguAssessment(AiguPrimitives.unavailable(0),
            new AiguSignals(r1, off, off, off, off, off, off, off, intraday, supply),
            AiguAssessment.Regime.NO_TRADE, AiguAssessment.Direction.NEUTRAL,
            50, List.of("reason"), List.of("invalidation"));
    }
}
