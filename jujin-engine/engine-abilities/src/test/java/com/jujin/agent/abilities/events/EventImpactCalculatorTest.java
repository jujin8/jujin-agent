package com.jujin.agent.abilities.events;

import com.jujin.agent.market.derive.EventImpactCalculator;

import com.jujin.agent.storage.KLineBar;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EventImpactCalculatorTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 1);

    @Test
    void computesForwardReturnsExcessAndMae() {
        var bars = series(130, 10.0, 0.1);
        var bench = series(130, 100.0, 0.2);
        var event = new EventImpactCalculator.EventInput(D0.plusDays(60), "公告",
            "关于收到立案告知书的公告", "监管风险");

        var r = EventImpactCalculator.compute(List.of(event), bars, bench);

        assertEquals(1, r.outcomes().size());
        var o = r.outcomes().get(0);
        assertEquals(0.03125, o.fwd5(), 1e-9);
        assertEquals(0.125, o.fwd20(), 1e-9);
        assertEquals(0.375, o.fwd60(), 1e-9);
        assertEquals(0.125 - (116.0 / 112.0 - 1), o.excess20(), 1e-9);
        assertEquals(15.1 / 16.0 - 1, o.mae20(), 1e-9);

        assertEquals(1, r.overall().samples());
        assertEquals(1.0, r.overall().winRate(), 1e-9);
        assertEquals(0.125, r.overall().mean20(), 1e-9);
        assertEquals("监管风险", r.byCategory().get(0).category());
    }

    @Test
    void skipsEventsOutsideBarCoverage() {
        var bars = series(70, 10.0, 0.1);
        var event = new EventImpactCalculator.EventInput(D0.plusDays(200), "公告",
            "未来事件", "其他公告");
        var r = EventImpactCalculator.compute(List.of(event), bars, List.of());
        assertTrue(r.outcomes().isEmpty());
        assertEquals(0, r.overall().samples());
    }

    @Test
    void groupsMultipleEventsByCategoryAndCountsWins() {
        var bars = series(130, 10.0, 0.1);
        var a = new EventImpactCalculator.EventInput(D0.plusDays(40), "公告", "分红公告", "分红");
        var b = new EventImpactCalculator.EventInput(D0.plusDays(50), "公告", "业绩预告", "业绩");
        var r = EventImpactCalculator.compute(List.of(a, b), bars, List.of());
        assertEquals(2, r.outcomes().size());
        assertEquals(2, r.byCategory().size());
        assertEquals(2, r.overall().samples());
        assertEquals(1.0, r.overall().winRate(), 1e-9);
    }

    private static List<KLineBar> series(int n, double base, double step) {
        var out = new ArrayList<KLineBar>(n);
        for (int i = 0; i < n; i++) {
            double close = base + step * i;
            out.add(bar(D0.plusDays(i), close, close - 1));
        }
        return out;
    }

    private static KLineBar bar(LocalDate d, double close, double low) {
        var c = BigDecimal.valueOf(close);
        return new KLineBar() {
            @Override public LocalDate date() { return d; }
            @Override public BigDecimal open() { return c; }
            @Override public BigDecimal high() { return c; }
            @Override public BigDecimal low() { return BigDecimal.valueOf(low); }
            @Override public BigDecimal close() { return c; }
            @Override public long volume() { return 1000; }
        };
    }
}
