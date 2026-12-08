package com.jujin.agent.local.http.handler;

import com.jujin.agent.market.client.ChannelPolicies;
import com.jujin.agent.market.client.HttpExecutor;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * `GET /api/metrics/channels` —— **各数据渠道的限流规则与实际压力**。
 *
 * <p>回答两个问题（这两个问题以前没人能回答）：
 * <ol>
 *   <li>这个渠道限到多少？（规则表里的 req/s）</li>
 *   <li>实际打上去多少、有没有被 429/403？（观测计数）</li>
 * </ol>
 *
 * <p><b>403 比 429 严重</b>：429 是"慢点"，403 往往意味着"已经进了风控名单"。
 * 所以两者分开计，且 `unregistered` 会把"没有配规则的 host"列出来 ——
 * 那是最容易被打爆的一类（默认 50 req/s）。
 */
public final class MetricsChannelsHandler implements RouteHandler {

    @Override public void handle(HttpExchange ctx) throws Exception {
        var policies = new LinkedHashMap<String, com.jujin.agent.http.dto.MetricsViews.ChannelPolicy>();
        ChannelPolicies.all().forEach((host, p) -> policies.put(host,
            new com.jujin.agent.http.dto.MetricsViews.ChannelPolicy(
                p.channel(), p.ratePerSecond(), p.timeout().toSeconds(),
                p.maxAttempts(), p.backoffMs())));

        var observed = new java.util.ArrayList<com.jujin.agent.http.dto.MetricsViews.ChannelObserved>();
        boolean anyBlocked = false;
        for (var s : HttpExecutor.stats()) {
            observed.add(new com.jujin.agent.http.dto.MetricsViews.ChannelObserved(
                s.host(),
                s.ratePerSecond(),       // -1 = 未配规则（用默认）
                s.requests(), s.status429(), s.status403(), s.errors(),
                Math.round(s.avgMillis())));
            // 有 403 = 可能已被风控
            if (s.status403() > 0) anyBlocked = true;
        }
        ctx.sendJson(200, new com.jujin.agent.http.dto.MetricsViews.ChannelsReport(
            policies, observed, anyBlocked));
    }
}
