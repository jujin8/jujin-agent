package com.jujin.agent.cloud.adapter.archive;


import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.object.CloudObjectRetention;
import com.jujin.agent.cloud.store.object.CloudObjectStorage;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 对象归档/清理定时任务。默认关闭（避免未经确认删除历史对象）；开启后按
 * {@code agent.object.retention.*} 配置，只对 PostgreSQL 对象后端生效。
 * 多副本用 cloud_archive_lease 选主。
 */
public final class CloudObjectArchiver implements RuntimeHook {

    private static final Logger LOG = LoggerFactory.getLogger(CloudObjectArchiver.class);
    private static final long LEASE_TTL_MS = 30 * 60 * 1000;

    private final CloudObjectRetention retention;
    private final CloudObjectStorage objects;
    private final boolean enabled;
    private final int liveDays;
    private final int archiveDays;
    private final int batch;
    private final long intervalMinutes;
    private final String ownerId = ownerId();
    private final AtomicReference<CloudObjectRetention.Report> lastReport = new AtomicReference<>();
    private volatile Instant lastRunAt;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon(true).name("cloud-object-archive").factory());
    private final ScheduledExecutorService renewalExecutor = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon(true).name("cloud-object-archive-lease").factory());

    @Inject
    public CloudObjectArchiver(CloudDatabase database, CloudObjectStorage objects,
            @Symbol("${agent.object.retention.enabled:false}") boolean enabled,
            @Symbol("${agent.object.retention.live-days:180}") int liveDays,
            @Symbol("${agent.object.retention.archive-days:730}") int archiveDays,
            @Symbol("${agent.object.retention.batch-size:500}") int batch,
            @Symbol("${agent.object.retention.interval-minutes:1440}") int intervalMinutes) {
        this.retention = new CloudObjectRetention(database, objects.maxObjectBytes());
        this.objects = objects;
        this.enabled = enabled;
        this.liveDays = Math.max(0, liveDays);
        this.archiveDays = Math.max(0, archiveDays);
        this.batch = Math.max(1, Math.min(batch, 10_000));
        this.intervalMinutes = Math.max(1, intervalMinutes);
    }

    @Override
    public void start(Container container) {
        if (!enabled) {
            LOG.info("[cloud] 对象归档未启用（agent.object.retention.enabled=false）");
            return;
        }
        if (!"postgres".equals(objects.backend())) {
            LOG.info("[cloud] 对象归档跳过：当前对象后端为 {}", objects.backend());
            return;
        }
        LOG.info("[cloud] 对象归档已启动：live={}d archive={}d interval={}m batch={}",
            liveDays, archiveDays, intervalMinutes, batch);
        runOnce();
        executor.scheduleWithFixedDelay(this::runOnce, intervalMinutes, intervalMinutes,
            TimeUnit.MINUTES);
    }

    /** 选主后执行一轮；异常不终止后续周期。 */
    void runOnce() {
        if (!retention.acquireLease(ownerId, LEASE_TTL_MS)) return;
        var renewal = renewalExecutor.scheduleWithFixedDelay(() -> {
            if (!retention.renewLease(ownerId, LEASE_TTL_MS)) {
                LOG.warn("[cloud] 对象归档租约续租失败（owner={}）", ownerId);
            }
        }, LEASE_TTL_MS / 3, LEASE_TTL_MS / 3, TimeUnit.MILLISECONDS);
        try {
            var report = retention.archiveAndPurge(liveDays, archiveDays, batch, false);
            lastReport.set(report);
            lastRunAt = Instant.now();
            LOG.info("[cloud] 对象归档完成 archived={} purged={} oversized={}（owner={}）",
                report.archived(), report.purged(), report.oversized(), ownerId);
        } catch (RuntimeException e) {
            LOG.warn("[cloud] 对象归档失败: {}", e.getMessage());
        } finally {
            renewal.cancel(false);
            retention.releaseLease(ownerId);
        }
    }

    /** 最近一次成功归档的结果；进程内观测/测试用。 */
    CloudObjectRetention.Report lastReport() {
        return lastReport.get();
    }

    Instant lastRunAt() {
        return lastRunAt;
    }

    @Override
    public void stop(Container container) {
        executor.shutdownNow();
        renewalExecutor.shutdownNow();
    }

    private static String ownerId() {
        try {
            return InetAddress.getLocalHost().getHostName() + ":" + ProcessHandle.current().pid()
                + ":" + UUID.randomUUID();
        } catch (Exception e) {
            return "replica-" + UUID.randomUUID();
        }
    }
}
