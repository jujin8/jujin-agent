package com.jujin.agent.market.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class SectorFreshnessTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 14);

    @Test
    void todayAndYesterdayAreFresh() {
        assertFalse(SectorFreshness.of(TODAY, TODAY).stale());
        assertFalse(SectorFreshness.of(TODAY.minusDays(1), TODAY).stale(),
            "周六的周五快照不应误报过期");
    }

    @Test
    void twoDaysOldIsStale() {
        var status = SectorFreshness.of(TODAY.minusDays(2), TODAY);
        assertTrue(status.stale());
        assertEquals(2L, status.staleDays());
        assertEquals(TODAY.minusDays(2), status.asOf());
    }

    @Test
    void missingSnapshotIsStaleAndHasNoAsOf() {
        var status = SectorFreshness.of(null, TODAY);
        assertTrue(status.stale());
        assertNull(status.asOf());
        assertNull(status.staleDays());
    }
}
