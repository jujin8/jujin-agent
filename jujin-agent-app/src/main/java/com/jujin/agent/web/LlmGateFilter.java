package com.jujin.agent.web;

import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.RouteHandler;

/**
 * LLM 门控过滤器 — LLM 未配置时对 {@link LlmGate} 白名单路径短路返回 503。
 *
 * <p>路由只注册真实 handler（不再有条件注册 503 占位路由）；本过滤器在
 * 路由匹配之前拦截，未就绪时直接响应。就绪时放行（next.handle）。
 */
public final class LlmGateFilter implements HttpFilter {

    private final boolean ready;

    public LlmGateFilter(boolean ready) {
        this.ready = ready;
    }

    @Override
    public void doFilter(HttpContext ctx, RouteHandler next) throws Exception {
        if (ready || !LlmGate.isLlmPath(ctx.path())) {
            next.handle(ctx);
            return;
        }
        ctx.sendJson(503, LlmGate.HELP);
    }
}
