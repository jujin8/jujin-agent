package com.jujin.agent.http.handlers.metrics;

import com.jujin.agent.app.ToolFreshnessHealth;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

/**
 * `GET /api/metrics/tool-freshness` —— 当前账户各会话的工具证据健康指标。
 *
 * <p>只读派生视图：当前过期证据、实时证据数量和告警历史，供监控面板排序/展示。
 */
public final class MetricsToolFreshnessHandler implements RouteHandler {

    private final ToolFreshnessHealth health;
    private final RequestAccounts accounts;

    @Inject
    public MetricsToolFreshnessHandler(ToolFreshnessHealth health, RequestAccounts accounts) {
        this.health = health;
        this.accounts = accounts;
    }

    @Override
    public void handle(HttpExchange ctx) throws Exception {
        ctx.sendJson(200, health.report(accounts.id()));
    }
}
