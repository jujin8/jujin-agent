package com.jujin.agent.scheduler;

import com.jujin.agent.scheduler.port.ScheduleStorePort;
import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.scheduler.ScheduleStore;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * **用户定时任务的触发循环**（MVP）。
 *
 * <h2>节奏：每 30 秒扫一次，而不是"按 nextFireAt 精确 sleep"</h2>
 * 精确 sleep 在系统休眠/时钟跳变后会漂（醒来时可能已过点一小时）；
 * 30 秒轮询 + 每次重算下次时间，是最稳且最简单的做法。代价是最多延迟 30 秒 ——
 * 对"每天 9 点推一次"这种用途完全无感。
 *
 * <h2>多账户</h2>
 * schedule 存在各自账户库里，所以要遍历账户。单进程内串行触发（一次只跑一个），
 * 避免多条 9:00 的任务同时打 LLM 把配额打满；真要并行再加并发上限。
 *
 * <h2>认领</h2>
 * 触发前必须 `claimDue`（CAS）成功；抢不到说明别的实例已经在跑，直接跳过。
 */
public final class ScheduleLoop {

    private static final Logger LOG = LoggerFactory.getLogger(ScheduleLoop.class);

    private static final long TICK_SECONDS = 30;

    private final ScheduleStorePort store;
    private final ScheduleRunner runner;
    private final AccountDirectoryPort accounts;
    private final String ownerId = instanceId();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon(true).name("user-schedule").factory());

    @Inject
    public ScheduleLoop(ScheduleStorePort store, ScheduleRunner runner, AccountDirectoryPort accounts) {
        this.store = store;
        this.runner = runner;
        this.accounts = accounts;
    }

    /** 副本标识：主机名 + pid；拿不到就随机 UUID。 */
    private static String instanceId() {
        try {
            return java.net.InetAddress.getLocalHost().getHostName()
                + ":" + ProcessHandle.current().pid();
        } catch (Exception e) {
            return "replica-" + java.util.UUID.randomUUID();
        }
    }

    /** 租约时长：大于一次常规任务；心跳会续租，崩溃后最多这么久被其他副本回收。 */
    static final long LEASE_TTL_MS = 5 * 60 * 1000;

    /** 启动（幂等）。 */
    public void start() {
        // 崩溃兜底：上次"已认领未重排"的任务按 cron 重新排期
        for (var a : accounts.list()) {
            try {
                store.rescheduleOrphans(a.accountId(),
                    cron -> ScheduleStore.nextFireAt(cron, System.currentTimeMillis()));
            } catch (RuntimeException e) {
                LOG.warn("[schedule] 重排失败 {}: {}", a.accountId(), e.getMessage());
            }
        }
        executor.scheduleWithFixedDelay(this::tick, TICK_SECONDS, TICK_SECONDS, TimeUnit.SECONDS);
        LOG.info("[schedule] 用户定时任务循环已启动（每 {} 秒扫一次）", TICK_SECONDS);
    }

    /** 停（测试/关闭用）。 */
    public void stop() {
        executor.shutdownNow();
    }

    /** 僵尸判定阈值：心跳超过这么久没续，判定为中断。 */
    static final long STALE_MS = 5 * 60 * 1000;

    /** 扫一遍：先收尸，再把到期的触发掉。 */
    void tick() {
        try {
            long now = System.currentTimeMillis();
            for (var account : accounts.list()) {
                try {
                    tickAccount(account, now);
                } catch (RuntimeException e) {
                    // 单个账户的存储抖动不能杀掉整个定时循环（周期任务抛出一次后会被
                    // ScheduledExecutorService 永久取消，所有账户都不再触发）。
                    LOG.warn("[schedule] 账户 {} tick 失败: {}",
                        account == null ? "?" : account.accountId(), e.getMessage(), e);
                }
            }
        } catch (RuntimeException e) {
            LOG.warn("[schedule] tick 失败: {}", e.getMessage(), e);
        }
    }

    private void tickAccount(com.jujin.agent.storage.AccountContext account, long now) {
        String accountId = account.accountId();
        // ① 收尸：进程被杀留下的 running 行 → interrupted，并重排该任务
        try {
            for (String sid : store.reclaimZombieRuns(accountId, now - STALE_MS)) {
                var s = store.get(accountId, sid);
                if (s != null && !s.paused() && s.nextFireAt() == 0) {
                    int failures = s.failureCount() + 1;
                    long retry = ScheduleStore.retryAt(failures, now);
                    store.finish(accountId, sid, retry, false, "运行中断（心跳超时）");
                    LOG.warn("[schedule] 回收中断运行：{}（连续失败 {} 次{}）", sid, failures,
                        failures >= ScheduleStore.MAX_CONSECUTIVE_FAILURES ? "，已自动停用" : "，退避重试");
                } else {
                    LOG.warn("[schedule] 回收中断运行：{}（无需重排）", sid);
                }
            }
        } catch (RuntimeException e) {
            LOG.debug("[schedule] 收尸失败 {}: {}", accountId, e.getMessage());
        }
        try {
            store.reclaimExpiredLeases(accountId, now);
        } catch (RuntimeException e) {
            LOG.debug("[schedule] 租约回收失败 {}: {}", accountId, e.getMessage());
        }
        for (var s : store.due(accountId, now)) {
            if (!store.claimDue(accountId, s.id(), s.nextFireAt(), ownerId, LEASE_TTL_MS)) {
                continue;   // 别的实例已认领
            }
            try {
                runner.fire(account, s, ownerId);
            } catch (RuntimeException e) {
                LOG.warn("[schedule] 触发失败 {}: {}", s.id(), e.getMessage());
                // 失败退避；连续失败达到阈值由 finish 自动停用。
                int failures = s.failureCount() + 1;
                store.finish(accountId, s.id(), ownerId,
                    ScheduleStore.retryAt(failures, System.currentTimeMillis()),
                    false, String.valueOf(e.getMessage()));
            }
        }
    }
}
