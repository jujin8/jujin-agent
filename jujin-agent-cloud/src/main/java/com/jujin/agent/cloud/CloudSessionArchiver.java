package com.jujin.agent.cloud;

import com.jujin.agent.cloud.store.PostgresSessionStore;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * cloud 会话事件归档 —— **每日定时**把超过保留期的完整月分区移入归档表并删除。
 *
 * <p>启动时先跑一次（重启/升级后立刻收敛），之后按固定间隔（默认 1440 分钟）执行。
 * 只处理已经过去的整月，当前月永不归档；多副本同时删除分区会有一个失败，
 * 属于幂等可接受竞态（表/注册项已不存在）。
 */
public final class CloudSessionArchiver implements RuntimeHook {

    private static final Logger LOG = LoggerFactory.getLogger(CloudSessionArchiver.class);

    private final PostgresSessionStore store;
    private final int retentionMonths;
    private final long intervalMinutes;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon(true).name("cloud-session-archive").factory());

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

    @Override
    public void start(Container container) {
        runArchive();
        executor.scheduleWithFixedDelay(this::runArchive, intervalMinutes, intervalMinutes,
            TimeUnit.MINUTES);
        LOG.info("[cloud] 会话归档已启动：保留 {} 个月，每 {} 分钟检查", retentionMonths, intervalMinutes);
    }

    /** 启动先跑一次 + 定时任务共用；异常不终止后续周期。 */
    void runArchive() {
        try {
            int archived = store.archiveOldPartitions(retentionMonths);
            if (archived > 0) {
                LOG.info("[cloud] 会话事件归档 {} 行（保留 {} 个月）", archived, retentionMonths);
            }
        } catch (RuntimeException e) {
            LOG.warn("[cloud] 会话事件归档跳过: {}", e.getMessage());
        }
    }

    @Override
    public void stop(Container container) {
        executor.shutdownNow();
    }
}
