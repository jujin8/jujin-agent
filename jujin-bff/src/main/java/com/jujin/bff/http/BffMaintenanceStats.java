package com.jujin.bff.http;

import java.util.concurrent.atomic.AtomicLong;

/** BFF 进程内维护观测：计数用于日志/测试，不暴露公网接口。 */
public final class BffMaintenanceStats {

    public record Snapshot(long loginRateLimited, long loginRateUnavailable,
                           long refreshTokensPurged, long loginWindowsPurged,
                           long cleanupRuns, long cleanupFailures,
                           long lastCleanupDurationMs, long lastCleanupAt,
                           long reconcileRuns, long reconcileFailures,
                           long reconcileChecked, long reconcileSettled,
                           long reconcileFailed, long reconcilePending,
                           long lastReconcileDurationMs, long lastReconcileAt) {}

    private final AtomicLong loginRateLimited = new AtomicLong();
    private final AtomicLong loginRateUnavailable = new AtomicLong();
    private final AtomicLong refreshTokensPurged = new AtomicLong();
    private final AtomicLong loginWindowsPurged = new AtomicLong();
    private final AtomicLong cleanupRuns = new AtomicLong();
    private final AtomicLong cleanupFailures = new AtomicLong();
    private final AtomicLong reconcileRuns = new AtomicLong();
    private final AtomicLong reconcileFailures = new AtomicLong();
    private final AtomicLong reconcileChecked = new AtomicLong();
    private final AtomicLong reconcileSettled = new AtomicLong();
    private final AtomicLong reconcileFailed = new AtomicLong();
    private final AtomicLong reconcilePending = new AtomicLong();
    private volatile long lastCleanupDurationMs;
    private volatile long lastCleanupAt;
    private volatile long lastReconcileDurationMs;
    private volatile long lastReconcileAt;

    public void loginRateLimited() {
        loginRateLimited.incrementAndGet();
    }

    public void loginRateUnavailable() {
        loginRateUnavailable.incrementAndGet();
    }

    public void cleanup(int refreshPurged, int loginPurged, long durationMs) {
        refreshTokensPurged.addAndGet(Math.max(0, refreshPurged));
        loginWindowsPurged.addAndGet(Math.max(0, loginPurged));
        cleanupRuns.incrementAndGet();
        lastCleanupDurationMs = Math.max(0, durationMs);
        lastCleanupAt = System.currentTimeMillis();
    }

    public void cleanupFailed(long durationMs) {
        cleanupRuns.incrementAndGet();
        cleanupFailures.incrementAndGet();
        lastCleanupDurationMs = Math.max(0, durationMs);
        lastCleanupAt = System.currentTimeMillis();
    }

    public void reconcile(int checked, int settled, int failed, int pending, long durationMs) {
        reconcileRuns.incrementAndGet();
        reconcileChecked.addAndGet(Math.max(0, checked));
        reconcileSettled.addAndGet(Math.max(0, settled));
        reconcileFailed.addAndGet(Math.max(0, failed));
        reconcilePending.addAndGet(Math.max(0, pending));
        lastReconcileDurationMs = Math.max(0, durationMs);
        lastReconcileAt = System.currentTimeMillis();
    }

    public void reconcileFailed(long durationMs) {
        reconcileRuns.incrementAndGet();
        reconcileFailures.incrementAndGet();
        lastReconcileDurationMs = Math.max(0, durationMs);
        lastReconcileAt = System.currentTimeMillis();
    }

    public Snapshot snapshot() {
        return new Snapshot(loginRateLimited.get(), loginRateUnavailable.get(),
            refreshTokensPurged.get(), loginWindowsPurged.get(),
            cleanupRuns.get(), cleanupFailures.get(),
            lastCleanupDurationMs, lastCleanupAt,
            reconcileRuns.get(), reconcileFailures.get(),
            reconcileChecked.get(), reconcileSettled.get(),
            reconcileFailed.get(), reconcilePending.get(),
            lastReconcileDurationMs, lastReconcileAt);
    }
}
