package com.jujin.agent.http.handlers.metrics;

import com.jujin.agent.llm.LlmUsageTracker;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * `GET /api/metrics/llm` —— LLM 用量与**前缀缓存命中**。
 *
 * <p><b>为什么这个端点值得存在</b>：在它之前，jujin 完全看不到"缓存命中了没有"。
 * 而缓存一旦被破坏（换掉保序容器、并行 map、重排工具顺序），
 * 症状只是"延迟/账单悄悄变差"—— **没人会去查**。有端点才有观测，有观测才谈得上守。
 *
 * <p>三个数各有含义，不能只看一个：
 * <ul>
 *   <li>{@code cacheHitRate} —— 前缀缓存命中率（按 token 加权）</li>
 *   <li>{@code avgFirstTokenMs} —— 首 token 延迟；**对本地单用户 agent，这是真正在意的指标**</li>
 *   <li>{@code requests / byModel} —— 调了多少次、花在哪个模型上</li>
 * </ul>
 */
public final class MetricsLlmHandler implements RouteHandler {

    @Override
    public void handle(HttpExchange ctx) throws Exception {
        var s = LlmUsageTracker.snapshot();
        // 按节点归属：回答"哪一步烧 token / 哪一步缓存没命中 / 哪一步首 token 慢"
        var roles = new LinkedHashMap<String, com.jujin.agent.http.dto.MetricsViews.RoleUsage>();
        s.byRole().forEach((role, u) -> {
            long total = u.cacheHit() + u.cacheMiss();
            roles.put(role, new com.jujin.agent.http.dto.MetricsViews.RoleUsage(
                u.requests(), u.promptTokens(),
                total <= 0 ? -1 : (double) u.cacheHit() / total,
                u.firstTokenSamples() <= 0 ? -1
                    : (double) u.firstTokenMsTotal() / u.firstTokenSamples()));
        });

        ctx.sendJson(200, new com.jujin.agent.http.dto.MetricsViews.LlmReport(
            s.requests(), s.promptTokens(), s.completionTokens(),
            s.cacheCreationTokens(), s.cacheHitTokens(), s.cacheMissTokens(),
            s.serverToolCalls(),
            // -1 = 无数据（provider 未上报），不以 0 冒充
            s.cacheHitRate(),
            s.firstTokenSamples(), s.avgFirstTokenMs(), s.firstTokenMsMax(),
            s.byModel(), roles,
            List.of(
                "cacheHitRate=-1 表示 provider 未上报缓存字段（非 0 命中）",
                "avgFirstTokenMs 只统计流式请求；非流式没有首 token 概念")));
    }
}
