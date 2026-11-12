package com.jujin.agent.cloud;

import com.jujin.agent.cloud.store.PostgresSessionStore;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * cloud 会话事件归档 —— 启动时把超过保留期的完整月分区移入归档表并删除。
 *
 * <p>只处理“已经过去的整月”，当前月永不归档；多副本同时启动时删除分区会有一个
 * 失败（表已不存在），这是幂等可接受的竞态。生产可再接入每日定时任务。
 */
public final class CloudSessionArchiver implements RuntimeHook {

    private static final Logger LOG = LoggerFactory.getLogger(CloudSessionArchiver.class);

    private final PostgresSessionStore store;
    private final int retentionMonths;

    @Inject
    public CloudSessionArchiver(PostgresSessionStore store,
            @com.jujin.freeway.ioc.annotation.Symbol("${agent.cloud.session.retention-months:12}")
            int retentionMonths) {
        this.store = store;
        this.retentionMonths = Math.max(1, retentionMonths);
    }

    @Override
    public void start(Container container) {
        try {
            int archived = store.archiveOldPartitions(retentionMonths);
            if (archived > 0) {
                LOG.info("[cloud] 会话事件归档 {} 行（保留 {} 个月）", archived, retentionMonths);
            }
        } catch (RuntimeException e) {
            LOG.warn("[cloud] 会话事件归档跳过: {}", e.getMessage());
        }
    }
}
