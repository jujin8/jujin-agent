package com.jujin.agent.local.market.collect;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class KlineWindowPlanTest {

    @Test
    void plansNearToFarWithoutGaps() {
        var floor = LocalDate.of(2015, 1, 1);
        var today = LocalDate.of(2026, 11, 19);
        var windows = KlineWindowPlan.plan(floor, today, 730);

        assertFalse(windows.isEmpty());
        assertEquals(today, windows.get(0).end(), "第一个窗口必须结束于今天");
        assertEquals(floor, windows.get(windows.size() - 1).start(), "最后一个窗口裁到地板");
        for (int i = 0; i < windows.size(); i++) {
            var w = windows.get(i);
            assertFalse(w.start().isAfter(w.end()));
            if (i > 0) {
                assertEquals(windows.get(i - 1).start().minusDays(1), w.end(),
                    "窗口之间不重叠且连续");
            }
        }
    }

    @Test
    void floorAfterTodayIsEmpty() {
        assertTrue(KlineWindowPlan.plan(LocalDate.of(2030, 1, 1),
            LocalDate.of(2026, 11, 19), 730).isEmpty());
    }

    @Test
    void singleDayWindowSupported() {
        var ws = KlineWindowPlan.plan(LocalDate.of(2026, 11, 18),
            LocalDate.of(2026, 11, 19), 1);
        assertEquals(2, ws.size());
        assertEquals(LocalDate.of(2026, 11, 19), ws.get(0).start());
        assertEquals(LocalDate.of(2026, 11, 18), ws.get(1).start());
    }
}
