package com.jujin.agent.quant.factor;

import com.jujin.agent.storage.KLineBar;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SingleStockEventStudyTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 1);

    @Test
    void matchesChannelsAndBuyAlias() {
        var r2 = new AiguDecision(AiguAction.BUY, AiguChannel.R2, 80, "", List.of(), false, 9);
        assertTrue(SingleStockEventStudy.matches("r2", r2));
        assertTrue(SingleStockEventStudy.matches("aigu_buy", r2));
        assertFalse(SingleStockEventStudy.matches("r4", r2));
        assertFalse(SingleStockEventStudy.matches("r1", r2));

        var r1 = new AiguDecision(AiguAction.AVOID, AiguChannel.R1, 75, "", List.of(), true,
            Double.NaN);
        assertTrue(SingleStockEventStudy.matches("r1", r1));
        assertFalse(SingleStockEventStudy.matches("aigu_buy", r1));

        var supply = new AiguDecision(AiguAction.AVOID, AiguChannel.NONE, 60, "", List.of(),
            false, Double.NaN);
        assertFalse(SingleStockEventStudy.matches("r1", supply));
    }

    @Test
    void runComputesForwardExcessAndMae() {
        var bars = series(130, 10.0, 0.1);
        var bench = series(130, 100.0, 0.2);
        LocalDate from = D0.plusDays(60);
        LocalDate to = D0.plusDays(129);

        // 只在第 61 根（index 60）触发一次 R2。
        var result = SingleStockEventStudy.run("r2", bars, bench, from, to,
            (sub, listed) -> sub.size() == 61
                ? new AiguDecision(AiguAction.BUY, AiguChannel.R2, 80, "test", List.of(),
                    false, 15.0)
                : new AiguDecision(AiguAction.NONE, AiguChannel.NONE, 0, "", List.of(),
                    false, Double.NaN));

        assertEquals(70, result.scanDays());
        assertEquals(1, result.events().size());
        var e = result.events().get(0);
        assertEquals(D0.plusDays(60), e.date());
        assertEquals(16.0, e.close(), 1e-9);
        assertEquals(0.03125, e.fwd5(), 1e-9);
        assertEquals(0.125, e.fwd20(), 1e-9);
        assertEquals(0.375, e.fwd60(), 1e-9);
        assertEquals(0.03125 - (113.0 / 112.0 - 1), e.excess5(), 1e-9);
        assertEquals(0.125 - (116.0 / 112.0 - 1), e.excess20(), 1e-9);
        // 窗口内最低价：index 61 的 low = close61 - 1 = 15.1
        assertEquals(15.1 / 16.0 - 1, e.mae20(), 1e-9);

        var s5 = result.stats().stream().filter(s -> s.horizon() == 5).findFirst().orElseThrow();
        assertEquals(1, s5.samples());
        assertEquals(1.0, s5.winRate(), 1e-9);
        assertEquals(0.03125, s5.mean(), 1e-9);
        assertEquals(0.03125, s5.median(), 1e-9);
        assertEquals(1, s5.excessSamples());
        assertEquals(1, result.maeSamples());
        assertEquals(15.1 / 16.0 - 1, result.meanMae(), 1e-9);
    }

    @Test
    void runWithoutBenchmarkKeepsReturnsAndLeavesExcessNull() {
        var bars = series(130, 10.0, 0.1);
        var result = SingleStockEventStudy.run("r2", bars, List.of(),
            D0.plusDays(60), D0.plusDays(129),
            (sub, listed) -> sub.size() == 61
                ? new AiguDecision(AiguAction.BUY, AiguChannel.R2, 80, "", List.of(), false, 15.0)
                : new AiguDecision(AiguAction.NONE, AiguChannel.NONE, 0, "", List.of(), false,
                    Double.NaN));

        assertEquals(1, result.events().size());
        assertEquals(0.125, result.events().get(0).fwd20(), 1e-9);
        assertNull(result.events().get(0).excess20());
        var s20 = result.stats().stream().filter(s -> s.horizon() == 20).findFirst().orElseThrow();
        assertEquals(1, s20.samples());
        assertEquals(0, s20.excessSamples());
        assertTrue(Double.isNaN(s20.meanExcess()));
    }

    @Test
    void runWithNoEventsReportsEmptyStats() {
        var result = SingleStockEventStudy.run("aigu_buy", series(70, 10, 0.1), List.of(),
            D0.plusDays(60), D0.plusDays(69),
            (sub, listed) -> new AiguDecision(AiguAction.NONE, AiguChannel.NONE, 0, "", List.of(),
                false, Double.NaN));

        assertEquals(10, result.scanDays());
        assertTrue(result.events().isEmpty());
        assertEquals(0, result.stats().get(0).samples());
        assertTrue(Double.isNaN(result.stats().get(0).mean()));
        assertEquals(0, result.maeSamples());
    }

    @Test
    void rejectsUnknownEventAndInvalidRange() {
        assertThrows(IllegalArgumentException.class, () -> SingleStockEventStudy.run("r9",
            series(70, 10, 0.1), List.of(), D0, D0.plusDays(69)));
        assertThrows(IllegalArgumentException.class, () -> SingleStockEventStudy.run("r2",
            series(70, 10, 0.1), List.of(), D0.plusDays(69), D0));
    }

    @Test
    void maeIsZeroWhenPriceNeverTradesBelowEventClose() {
        var bars = List.of(bar(D0, 10, 10), bar(D0.plusDays(1), 11, 10.8),
            bar(D0.plusDays(2), 12, 11.9));
        assertEquals(0.0, SingleStockEventStudy.mae(bars, 0, 2), 1e-9);
    }

    @Test
    void meanAndMedianHandleEmptyAndEvenSamples() {
        assertTrue(Double.isNaN(SingleStockEventStudy.mean(List.of())));
        assertTrue(Double.isNaN(SingleStockEventStudy.median(List.of())));
        assertEquals(2.0, SingleStockEventStudy.mean(List.of(1.0, 2.0, 3.0)), 1e-9);
        assertEquals(2.0, SingleStockEventStudy.median(List.of(3.0, 1.0, 2.0)), 1e-9);
        assertEquals(2.5, SingleStockEventStudy.median(List.of(1.0, 3.0, 2.0, 4.0)), 1e-9);
    }

    // ── helpers ────────────────────────────────────────────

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
