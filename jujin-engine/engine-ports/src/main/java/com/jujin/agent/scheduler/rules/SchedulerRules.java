package com.jujin.agent.scheduler.rules;

import com.jujin.agent.storage.MarketTime;
import com.jujin.agent.storage.cron.CronDelay;

import java.time.Instant;

/** 用户调度器的纯策略：失败上限、退避、下一次 cron 触发时间。 */
public final class SchedulerRules {

    public static final int MAX_CONSECUTIVE_FAILURES = 3;
    public static final long BACKOFF_STEP_MS = 5_000;
    public static final long MAX_BACKOFF_MS = 300_000;

    private SchedulerRules() {}

    public static long retryAt(int failureCount, long nowMs) {
        if (failureCount >= MAX_CONSECUTIVE_FAILURES) return 0;
        long delay = Math.min(MAX_BACKOFF_MS,
            BACKOFF_STEP_MS * Math.max(1, failureCount));
        return nowMs + delay;
    }

    public static long nextFireAt(String cron, long nowMs) {
        long delay = CronDelay.msUntilNext(cron, Instant.ofEpochMilli(nowMs), MarketTime.CN_ZONE);
        return delay < 0 ? 0 : nowMs + delay;
    }
}
