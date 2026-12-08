package com.jujin.agent.cloud.adapter.archive;


import com.jujin.agent.cloud.store.session.PostgresSessionStore;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * cloud 会话事件归档 —— **选主 + 每日定时**把超过保留期的完整月分区归档。
 *
 * <p>每个副本都会起定时器，但只有拿到 `cloud_archive_lease` 的副本执行归档；
 * 租约过期后其他副本可接管。启动先试一次，之后每
 * `agent.cloud.session.archive-interval-minutes`（默认 1440）重试。
 */
public final class CloudSessionArchiver implements RuntimeHook {

    private static final Logger LOG = LoggerFactory.getLogger(CloudSessionArchiver.class);
    private static final long LEASE_TTL_MS = 30 * 60 * 1000;

    private final PostgresSessionStore store;
    private final int retentionMonths;
    private final long intervalMinutes;
    private final String ownerId = ownerId();
    private volatile int lastArchived;
    private volatile Instant lastRunAt;
    private volatile String lastError;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon(true).name("cloud-session-archive").factory());
    /** 归档本身可能超过 30 分钟；续租必须跑在独立线程，不能被归档任务堵住。 */
    private final ScheduledExecutorService renewalExecutor = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon(true).name("cloud-session-archive-lease").factory());

    @Inject
    public CloudSessionArchiver(PostgresSessionStore store,
            @com.jujin.freeway.ioc.annotation.Symbol("${agent.cloud.session.retention-months:12}")
            int retentionMonths,
            @com.jujin.freeway.ioc.annotation.Symbol("${agent.cloud.session.archive-interval-minutes:1440}")
            int intervalMinutes) {
        this.store = store;
        this.retentionMonths = Math.max(1, retentionMonths);
        this.intervalMinutes = Math.max(1, intervalMinutes);
    }

    private static String ownerId() {
        try {
            return java.net.InetAddress.getLocalHost().getHostName()
                + ":" + ProcessHandle.current().pid() + ":" + UUID.randomUUID();
        } catch (Exception e) {
            return "replica-" + UUID.randomUUID();
        }
    }

    @Override
    public void start(Container container) {
        runArchiveAsLeader();
        executor.scheduleWithFixedDelay(this::runArchiveAsLeader, intervalMinutes, intervalMinutes,
            TimeUnit.MINUTES);
        LOG.info("[cloud] 会话归档已启动：保留 {} 个月，每 {} 分钟选主检查",
            retentionMonths, intervalMinutes);
    }

    /** 只有选主成功的副本执行；异常不终止后续周期。 */
    void runArchiveAsLeader() {
        if (!store.acquireArchiveLease(ownerId, LEASE_TTL_MS)) {
            LOG.debug("[cloud] 本副本未取得归档租约，跳过本轮");
            return;
        }
        var renewal = renewalExecutor.scheduleWithFixedDelay(() -> {
            if (!store.renewArchiveLease(ownerId, LEASE_TTL_MS)) {
                LOG.warn("[cloud] 归档租约续租失败，另一副本可能已接管（owner={}）", ownerId);
            }
        }, LEASE_TTL_MS / 3, LEASE_TTL_MS / 3, TimeUnit.MILLISECONDS);
        try {
            int archived = store.archiveOldPartitions(retentionMonths);
            lastArchived = archived;
            lastRunAt = Instant.now();
            lastError = null;
            LOG.info("[cloud] 会话事件归档完成 archived={} owner={} retentionMonths={}",
                archived, ownerId, retentionMonths);
        } catch (RuntimeException e) {
            lastError = e.getMessage();
            LOG.warn("[cloud] 会话事件归档跳过: {}", e.getMessage());
        } finally {
            renewal.cancel(false);
            store.releaseArchiveLease(ownerId);
        }
    }

    /** 最近一轮归档结果；进程内观测/测试用。 */
    int lastArchived() {
        return lastArchived;
    }

    Instant lastRunAt() {
        return lastRunAt;
    }

    String lastError() {
        return lastError;
    }

    @Override
    public void stop(Container container) {
        executor.shutdownNow();
        renewalExecutor.shutdownNow();
    }
}
