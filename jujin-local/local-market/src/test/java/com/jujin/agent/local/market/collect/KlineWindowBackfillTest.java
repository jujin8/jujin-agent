package com.jujin.agent.local.market.collect;

import com.jujin.agent.market.client.TencentFqKLineClient;
import com.jujin.agent.storage.KLineBar;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class KlineWindowBackfillTest {

    private static KLineBar bar(LocalDate d) {
        return new TencentFqKLineClient.TencentFqKLine(d,
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, 1);
    }

    private static KlineWindowProgress window(String start, String end) {
        var p = new KlineWindowProgress();
        p.start = start;
        p.end = end;
        p.total = 0;
        return p;
    }

    private static KlineWindowBackfill.Control control(AtomicBoolean cancelled) {
        return new KlineWindowBackfill.Control() {
            @Override public boolean cancelled() { return cancelled.get(); }
            @Override public void save(boolean force) { }
        };
    }

    @Test
    void emptyHistoryIsSkippedNotFailed() {
        var p = window("2015-01-01", "2016-12-31");
        p.total = 2;
        var written = new ArrayList<String>();
        var outcome = KlineWindowBackfill.run(List.of("A", "B"), p,
            (code, s, e) -> code.equals("A") ? List.of() : List.of(bar(s)),
            (code, bars) -> written.add(code), control(new AtomicBoolean()), 0, 1, ms -> { });

        assertEquals(KlineWindowBackfill.Outcome.DONE, outcome);
        assertEquals(1, p.skipped);
        assertEquals(1, p.completed);
        assertEquals(0, p.failed);
        assertEquals(List.of("B"), written);
        assertEquals("done", p.status);
    }

    @Test
    void resumesFromCursorWithoutReprocessing() {
        var p = window("2015-01-01", "2016-12-31");
        var cancelled = new AtomicBoolean();
        var seen = new ArrayList<String>();
        var first = KlineWindowBackfill.run(List.of("A", "B", "C"), p,
            (code, s, e) -> List.of(bar(s)),
            (code, bars) -> {
                seen.add(code);
                if (code.equals("A")) cancelled.set(true);
            }, control(cancelled), 0, 1, ms -> { });

        assertEquals(KlineWindowBackfill.Outcome.CANCELLED, first);
        assertEquals(List.of("A"), seen);
        assertEquals("A", p.cursor);

        cancelled.set(false);
        var second = KlineWindowBackfill.run(List.of("A", "B", "C"), p,
            (code, s, e) -> List.of(bar(s)),
            (code, bars) -> seen.add(code), control(cancelled), 0, 1, ms -> { });

        assertEquals(KlineWindowBackfill.Outcome.DONE, second);
        assertEquals(List.of("A", "B", "C"), seen, "第二次不得重扫 A");
        assertEquals(3, p.completed);
    }

    @Test
    void consecutiveNetworkErrorsPauseInsteadOfCrashingThroughUniverse() {
        var p = window("2015-01-01", "2016-12-31");
        var codes = new ArrayList<String>();
        for (int i = 0; i < 20; i++) codes.add("C" + i);

        var outcome = KlineWindowBackfill.run(codes, p,
            (code, s, e) -> { throw new java.io.IOException("offline"); },
            (code, bars) -> { }, control(new AtomicBoolean()), 0, 1, ms -> { });

        assertEquals(KlineWindowBackfill.Outcome.PAUSED, outcome);
        assertEquals("paused", p.status);
        assertEquals(KlineWindowBackfill.MAX_CONSECUTIVE_NETWORK_ERRORS, p.failed);
        assertTrue(p.nextIndex > 0);
    }

    @Test
    void retriesEachFailedCodeThreeTimesBeforeGivingUp() {
        var p = window("2015-01-01", "2016-12-31");
        var attempts = new AtomicInteger();
        var outcome = KlineWindowBackfill.run(List.of("A"), p,
            (code, s, e) -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("bad payload");
            },
            (code, bars) -> { }, control(new AtomicBoolean()), 0, 1, ms -> { });

        assertEquals(KlineWindowBackfill.Outcome.DONE, outcome);
        assertEquals(KlineWindowBackfill.MAX_ATTEMPTS, attempts.get(), "每个代码最多尝试 3 次");
        assertEquals(1, p.failed);
    }

    @Test
    void errorsAreCapped() {
        var p = window("2015-01-01", "2016-12-31");
        var codes = new ArrayList<String>();
        for (int i = 0; i < 30; i++) codes.add("C" + i);

        var outcome = KlineWindowBackfill.run(codes, p,
            (code, s, e) -> { throw new IllegalStateException("bad payload"); },
            (code, bars) -> { }, control(new AtomicBoolean()), 0, 1, ms -> { });

        assertEquals(KlineWindowBackfill.Outcome.DONE, outcome);
        assertEquals(30, p.failed);
        assertEquals(KlineWindowBackfill.MAX_ERRORS, p.errors.size());
    }
}
