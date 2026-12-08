package com.jujin.bff;

import com.jujin.bff.http.BffMaintenanceStats;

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
        stats.reconcile(10, 6, 2, 2, 21);
        stats.reconcileFailed(9);

        var snapshot = stats.snapshot();
        assertEquals(2, snapshot.loginRateLimited());
        assertEquals(1, snapshot.loginRateUnavailable());
        assertEquals(3, snapshot.refreshTokensPurged());
        assertEquals(1, snapshot.loginWindowsPurged());
        assertEquals(2, snapshot.cleanupRuns());
        assertEquals(1, snapshot.cleanupFailures());
        assertEquals(7, snapshot.lastCleanupDurationMs());
        assertTrue(snapshot.lastCleanupAt() > 0);
        assertEquals(2, snapshot.reconcileRuns());
        assertEquals(1, snapshot.reconcileFailures());
        assertEquals(10, snapshot.reconcileChecked());
        assertEquals(6, snapshot.reconcileSettled());
        assertEquals(2, snapshot.reconcileFailed());
        assertEquals(2, snapshot.reconcilePending());
        assertEquals(9, snapshot.lastReconcileDurationMs());
        assertTrue(snapshot.lastReconcileAt() > 0);
    }
}
