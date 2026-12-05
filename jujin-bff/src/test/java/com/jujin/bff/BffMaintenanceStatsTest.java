package com.jujin.bff;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BffMaintenanceStatsTest {

    @Test
    void countsRateLimitEventsAndCleanupResults() {
        var stats = new BffMaintenanceStats();
        stats.loginRateLimited();
        stats.loginRateLimited();
        stats.loginRateUnavailable();
        stats.cleanup(3, 1, 12);
        stats.cleanupFailed(7);

        var snapshot = stats.snapshot();
        assertEquals(2, snapshot.loginRateLimited());
        assertEquals(1, snapshot.loginRateUnavailable());
        assertEquals(3, snapshot.refreshTokensPurged());
        assertEquals(1, snapshot.loginWindowsPurged());
        assertEquals(2, snapshot.cleanupRuns());
        assertEquals(1, snapshot.cleanupFailures());
        assertEquals(7, snapshot.lastCleanupDurationMs());
        assertTrue(snapshot.lastCleanupAt() > 0);
    }
}
