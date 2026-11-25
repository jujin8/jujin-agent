package com.jujin.agent.quant.factor;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.db.KlineStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AiguRuleEngineTest {

    @Test
    void r1OverridesBuyAndRequiresExit() {
        var a = assessment(on("R1"), on("R2"));
        var d = AiguRuleEngine.decide(a, List.of());
        assertEquals(AiguAction.AVOID, d.action());
        assertEquals(AiguChannel.R1, d.channel());
        assertTrue(d.exitExisting());
        assertTrue(d.reason().contains("平仓"));
    }

    @Test
    void intradayVetoOverridesBuyWithoutForcingExit() {
        var a = assessment(off(), on("R2"), off(), off(), off(), off(), off(), off(),
            on("分时否决"), off());
        var d = AiguRuleEngine.decide(a, List.of());
        assertEquals(AiguAction.AVOID, d.action());
        assertEquals(AiguChannel.NONE, d.channel());
        assertFalse(d.exitExisting());
    }

    @Test
    void r5IsPreferredOverR2() {
        var a = assessment(off(), on("R2"), off(), off(), on("R5"), off(), off(), off(),
            off(), off());
        var d = AiguRuleEngine.decide(a, List.of());
        assertEquals(AiguAction.BUY, d.action());
        assertEquals(AiguChannel.R5, d.channel());
    }

    @Test
    void r8IsWatchOnly() {
        var a = assessment(off(), off(), off(), off(), off(), off(), off(), on("R8"));
        var d = AiguRuleEngine.decide(a, List.of());
        assertEquals(AiguAction.WATCH, d.action());
        assertEquals(AiguChannel.R8, d.channel());
        assertFalse(d.hasStopLoss());
    }

    @Test
    void noSignalMeansCash() {
        var d = AiguRuleEngine.decide(assessment(off(), off()), List.of());
        assertEquals(AiguAction.NONE, d.action());
        assertEquals(AiguChannel.NONE, d.channel());
    }

    @Test
    void buyCarriesStrictStopAndInvalidation() {
        var a = assessment(off(), on("R2"));
        var d = AiguRuleEngine.decide(a, bars(100, 90, 91));
        assertEquals(AiguAction.BUY, d.action());
        assertEquals(AiguChannel.R2, d.channel());
        assertTrue(d.hasStopLoss());
        assertEquals(90.0, d.stopLoss(), 1e-9);
        assertTrue(d.invalidation().contains("invalidation"));
    }

    @Test
    void r1DecisionHasNoBuyStop() {
        var d = AiguRuleEngine.decide(assessment(on("R1"), off()), bars(100, 90));
        assertEquals(AiguAction.AVOID, d.action());
        assertFalse(d.hasStopLoss());
    }

    // ── helpers ────────────────────────────────────────────────

    private static AiguSignals.Signal on(String reason) {
        return AiguSignals.Signal.active(70, reason);
    }

    private static AiguSignals.Signal off() {
        return AiguSignals.Signal.inactive("");
    }

    private static AiguAssessment assessment(AiguSignals.Signal r1, AiguSignals.Signal r2) {
        return assessment(r1, r2, off(), off(), off(), off(), off(), off(), off(), off());
    }

    private static AiguAssessment assessment(AiguSignals.Signal r1, AiguSignals.Signal r2,
                                             AiguSignals.Signal r3, AiguSignals.Signal r4,
                                             AiguSignals.Signal r5, AiguSignals.Signal r6,
                                             AiguSignals.Signal r7, AiguSignals.Signal r8) {
        return assessment(r1, r2, r3, r4, r5, r6, r7, r8, off(), off());
    }

    private static AiguAssessment assessment(AiguSignals.Signal r1, AiguSignals.Signal r2,
                                             AiguSignals.Signal r3, AiguSignals.Signal r4,
                                             AiguSignals.Signal r5, AiguSignals.Signal r6,
                                             AiguSignals.Signal r7, AiguSignals.Signal r8,
                                             AiguSignals.Signal intraday,
                                             AiguSignals.Signal supply) {
        return new AiguAssessment(AiguPrimitives.unavailable(0),
            new AiguSignals(r1, r2, r3, r4, r5, r6, r7, r8, intraday, supply),
            AiguAssessment.Regime.NO_TRADE, AiguAssessment.Direction.NEUTRAL,
            50, List.of("reason"), List.of("invalidation"));
    }

    private static List<KLineBar> bars(double... lows) {
        var out = new ArrayList<KLineBar>(lows.length);
        var d = LocalDate.of(2026, 1, 1);
        for (int i = 0; i < lows.length; i++) {
            double low = lows[i];
            out.add(new KlineStore.Bar(d.plusDays(i),
                BigDecimal.valueOf(low + 2), BigDecimal.valueOf(low + 3),
                BigDecimal.valueOf(low), BigDecimal.valueOf(low + 2),
                1000L, BigDecimal.ZERO));
        }
        return out;
    }
}
