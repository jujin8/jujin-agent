package com.jujin.bff;

import java.util.concurrent.atomic.AtomicLong;

/** BFF 进程内维护观测：计数用于日志/测试，不暴露公网接口。 */
final class BffMaintenanceStats {

    public record Snapshot(long loginRateLimited, long loginRateUnavailable,
                           long refreshTokensPurged, long loginWindowsPurged,
                           long cleanupRuns, long cleanupFailures,
                           long lastCleanupDurationMs, long lastCleanupAt) {}

    private final AtomicLong loginRateLimited = new AtomicLong();
    private final AtomicLong loginRateUnavailable = new AtomicLong();
    private final AtomicLong refreshTokensPurged = new AtomicLong();
    private final AtomicLong loginWindowsPurged = new AtomicLong();
    private final AtomicLong cleanupRuns = new AtomicLong();
    private final AtomicLong cleanupFailures = new AtomicLong();
    private volatile long lastCleanupDurationMs;
    private volatile long lastCleanupAt;

    void loginRateLimited() {
        loginRateLimited.incrementAndGet();
    }

    void loginRateUnavailable() {
        loginRateUnavailable.incrementAndGet();
    }

    void cleanup(int refreshPurged, int loginPurged, long durationMs) {
        refreshTokensPurged.addAndGet(Math.max(0, refreshPurged));
        loginWindowsPurged.addAndGet(Math.max(0, loginPurged));
        cleanupRuns.incrementAndGet();
        lastCleanupDurationMs = Math.max(0, durationMs);
        lastCleanupAt = System.currentTimeMillis();
    }

    void cleanupFailed(long durationMs) {
        cleanupRuns.incrementAndGet();
        cleanupFailures.incrementAndGet();
        lastCleanupDurationMs = Math.max(0, durationMs);
        lastCleanupAt = System.currentTimeMillis();
    }

    Snapshot snapshot() {
        return new Snapshot(loginRateLimited.get(), loginRateUnavailable.get(),
            refreshTokensPurged.get(), loginWindowsPurged.get(),
            cleanupRuns.get(), cleanupFailures.get(),
            lastCleanupDurationMs, lastCleanupAt);
    }
}
