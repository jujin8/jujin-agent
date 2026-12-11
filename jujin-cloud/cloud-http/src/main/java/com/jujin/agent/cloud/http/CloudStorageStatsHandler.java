package com.jujin.agent.cloud.http;

import com.jujin.agent.cloud.store.object.CloudStorageStats;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

/**
 * 只读运维端点：{@code GET /internal/v1/metrics/storage}。
 *
 * <p>返回 {@link CloudStorageStats.Snapshot} 的完整 JSON（dataset/分区/对象存储），
 * 供外部运维客户端做存储面板；Cloud 本身不托管 UI。
 */
public final class CloudStorageStatsHandler implements RouteHandler {

    private final CloudStorageStats stats;

    @Inject
    public CloudStorageStatsHandler(CloudStorageStats stats) {
        this.stats = stats;
    }

    @Override
    public void handle(HttpExchange ctx) throws Exception {
        ctx.sendJson(200, CloudStorageStatsView.of(stats.snapshot()));
    }
}
