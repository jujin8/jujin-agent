package com.jujin.agent.scheduler;

import com.jujin.agent.scheduler.port.SchedulerLeasePort;
import com.jujin.agent.scheduler.port.SchedulerJobPort;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 基础设施调度器的选主协调器。
 *
 * <p>每个副本都创建它，但只有拿到 {@link SchedulerLeasePort} 的副本会
 * {@link ScheduleManager#start()}；standby 副本按 tick 周期重试接管。续租失败时
 * 立即暂停新触发（不杀正在跑的任务），等租约过期后由新 leader 接管。
 *
 * <p>任务体再包一层 {@link SchedulerJobPort}：leader 切换窗口里旧任务可能还在跑，
 * 任务级锁才是"同一 collect 只跑一次"的正确性边界。
 */
public final class SchedulerCoordinator {

    private static final Logger LOG = LoggerFactory.getLogger("com.jujin.agent.scheduler");

    static final long DEFAULT_LEASE_TTL_MS = 30_000;
    static final long DEFAULT_TICK_MS = 10_000;
    static final long DEFAULT_JOB_TTL_MS = 120_000;

    record Timing(long leaseTtlMs, long tickMs, long jobTtlMs) {
        static Timing from(SymbolSource cfg) {
            return new Timing(
                seconds(cfg, SchedulerSettings.LEASE_TTL, 30) * 1000,
                seconds(cfg, SchedulerSettings.LEASE_TICK, 10) * 1000,
                seconds(cfg, SchedulerSettings.JOB_TTL, 120) * 1000);
        }

        private static long seconds(SymbolSource cfg, String key, long fallback) {
            String raw = SchedulerSettings.get(cfg, key, String.valueOf(fallback));
            try {
                return Math.max(1, Long.parseLong(raw == null ? "" : raw.strip()));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(key + " 必须是正整数秒，实际为 '" + raw + "'");
            }
        }
    }

    private final ScheduleManager manager;
    private final SchedulerLeasePort leases;
    private final SchedulerJobPort jobs;
    private final SchedulerMode mode;
    private final Timing timing;
    private final String owner = ownerId();
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon(true).name("scheduler-lease").factory());
    private final ScheduledExecutorService jobTicker = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon(true).name("scheduler-job-lease").factory());

    private volatile boolean running;
    private volatile boolean leader;
    private volatile long leaseExpiresAt;

    @Inject
    public SchedulerCoordinator(ScheduleManager manager, SchedulerLeasePort leases,
                                SchedulerJobPort jobs, SymbolSource cfg) {
        this(manager, leases, jobs, SchedulerMode.resolve(cfg), Timing.from(cfg));
    }

    SchedulerCoordinator(ScheduleManager manager, SchedulerLeasePort leases,
                         SchedulerJobPort jobs, SchedulerMode mode, Timing timing) {
        this.manager = manager;
        this.leases = leases;
        this.jobs = jobs;
        this.mode = mode;
        this.timing = timing;
    }

    public SchedulerMode mode() {
        return mode;
    }

    public boolean isLeader() {
        return leader;
    }

    /**
     * 注册一个基础设施任务；任务体自动带任务级锁。
     *
     * <p>{@code mode=off} 时不注册 —— 停用的副本连任务表都不该出现，否则
     * 运维会误以为它只是暂时没抢到 leader。
     */
    public ScheduleManager register(String id, String cron, Runnable action) {
        if (mode == SchedulerMode.OFF) return manager;
        return manager.register(id, cron, guarded(id, action));
    }

    /** 启动选主；standby 只起重试 tick，不启动任务执行器。 */
    public synchronized void start() {
        start(true);
    }

    synchronized void start(boolean background) {
        if (mode == SchedulerMode.OFF) {
            LOG.info("[scheduler] infrastructure scheduler disabled "
                + "(agent.scheduler.infrastructure-mode=off)");
            return;
        }
        if (running) return;
        running = true;
        // 先默认拒绝触发：standby 的手动 run 也不能绕过 leader 选主，
        // 只有 tick() 真拿到租约后才恢复。
        manager.pauseTriggers();
        tick();
        if (background) {
            ticker.scheduleWithFixedDelay(this::safeTick, timing.tickMs(), timing.tickMs(),
                TimeUnit.MILLISECONDS);
        }
    }

    public synchronized void stop() {
        running = false;
        ticker.shutdownNow();
        jobTicker.shutdownNow();
        try {
            leases.release(owner);
        } catch (RuntimeException e) {
            LOG.warn("[scheduler] release leader lease failed: {}", e.getMessage());
        }
        leader = false;
        leaseExpiresAt = 0;
        manager.stop();
    }

    /** 一次选主 tick：leader 续租，standby 尝试接管。测试直接调用它，不依赖时钟。 */
    synchronized void tick() {
        if (!running || mode == SchedulerMode.OFF) return;
        long now = System.currentTimeMillis();
        if (leader) {
            boolean renewed;
            try {
                renewed = leases.renew(owner, timing.leaseTtlMs());
            } catch (RuntimeException e) {
                renewed = false;
                LOG.warn("[scheduler] leader lease renew failed: {}", e.getMessage());
            }
            if (!renewed) {
                leader = false;
                leaseExpiresAt = 0;
                manager.pauseTriggers();
                LOG.warn("[scheduler] leader lease lost (owner={}) —— 已暂停新触发，等待接管",
                    owner);
            } else {
                leaseExpiresAt = now + timing.leaseTtlMs();
            }
            return;
        }
        boolean acquired;
        try {
            acquired = leases.tryAcquire(owner, timing.leaseTtlMs());
        } catch (RuntimeException e) {
            LOG.warn("[scheduler] leader lease acquire failed: {}", e.getMessage());
            return;
        }
        if (!acquired) return;
        leader = true;
        leaseExpiresAt = now + timing.leaseTtlMs();
        manager.resumeTriggers();
        manager.start();
        LOG.info("[scheduler] leader acquired (owner={}, mode={})", owner,
            mode.name().toLowerCase(Locale.ROOT));
    }

    /**
     * 任务体的互斥包装。抢不到锁说明另一副本正在跑同一任务，本轮直接跳过；
     * run 账本记录 OK/FAILED，锁续租失败只告警（任务继续，正确性靠 TTL 兜底）。
     */
    Runnable guarded(String id, Runnable action) {
        return () -> {
            long now = System.currentTimeMillis();
            String runId = id + "-" + Long.toHexString(now) + "-"
                + UUID.randomUUID().toString().substring(0, 8);
            try {
                if (!jobs.tryStart(id, runId, owner, timing.jobTtlMs())) {
                    LOG.info("[{}] skipped: another replica holds the job lock", id);
                    return;
                }
            } catch (RuntimeException e) {
                LOG.warn("[{}] job lock acquire failed: {}", id, e.getMessage());
                return;
            }
            ScheduledFuture<?> renewal = null;
            try {
                long every = Math.max(1000, timing.jobTtlMs() / 3);
                renewal = jobTicker.scheduleWithFixedDelay(() -> {
                    try {
                        if (!jobs.renew(id, owner, timing.jobTtlMs())) {
                            LOG.warn("[{}] job lock renewal failed (owner={}, runId={})",
                                id, owner, runId);
                        }
                    } catch (RuntimeException e) {
                        // 周期任务抛异常会被永久取消续租；单次 DB 抖动吞在 tick 内，下次继续。
                        LOG.warn("[{}] job lock renewal error (owner={}, runId={}): {}",
                            id, owner, runId, e.getMessage());
                    }
                }, every, every, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                LOG.warn("[{}] job lock renewal disabled during shutdown", id);
            }
            try {
                action.run();
                finishQuietly(id, runId, "OK", null);
            } catch (RuntimeException | Error e) {
                finishQuietly(id, runId, "FAILED", messageOf(e));
                throw e;
            } finally {
                if (renewal != null) renewal.cancel(false);
            }
        };
    }

    /** 跨副本视角：leader、租约到期时间与最近 run。 */
    public Map<String, Object> status(int recentLimit) {
        var out = new LinkedHashMap<String, Object>();
        out.put("mode", mode.name().toLowerCase(Locale.ROOT));
        out.put("leader", leader);
        out.put("owner", owner);
        out.put("leaseExpiresAt", leaseExpiresAt > 0
            ? Instant.ofEpochMilli(leaseExpiresAt).toString() : null);
        out.put("accepting", leader && manager.acceptingTriggers());
        var recent = new ArrayList<Map<String, Object>>();
        try {
            for (SchedulerJobPort.Run run : jobs.recent(Math.max(0, recentLimit))) {
                var item = new LinkedHashMap<String, Object>();
                item.put("job", run.job());
                item.put("runId", run.runId());
                item.put("owner", run.owner());
                item.put("startedAt", Instant.ofEpochMilli(run.startedAt()).toString());
                item.put("finishedAt", run.finishedAt() == null ? null
                    : Instant.ofEpochMilli(run.finishedAt()).toString());
                item.put("status", run.status());
                item.put("error", run.error());
                recent.add(item);
            }
        } catch (RuntimeException e) {
            out.put("runsError", e.getMessage());
        }
        out.put("recentRuns", recent);
        return out;
    }

    private void safeTick() {
        try {
            tick();
        } catch (Throwable e) {
            LOG.warn("[scheduler] lease tick failed: {}", e.toString());
        }
    }

    private void finishQuietly(String id, String runId, String status, String error) {
        try {
            jobs.finish(id, runId, owner, status, error);
        } catch (RuntimeException e) {
            LOG.warn("[{}] write run record failed: {}", id, e.getMessage());
        }
    }

    private static String messageOf(Throwable e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    private static String ownerId() {
        try {
            return InetAddress.getLocalHost().getHostName()
                + ":" + ProcessHandle.current().pid() + ":" + UUID.randomUUID();
        } catch (Exception e) {
            return "replica-" + UUID.randomUUID();
        }
    }
}
