package com.jujin.agent.web;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;

/**
 * LLM 门控过滤器 — LLM 未配置时对 {@link LlmGate} 白名单路径短路返回 503。
 *
 * <p>路由只注册真实 handler（不再有条件注册 503 占位路由）；本过滤器在
 * 路由匹配之前拦截，未就绪时直接响应。就绪时放行（next.handle）。
 *
 * <p>就绪态每次请求从容器级联现算（filter 由容器实例化并注入 {@link SymbolSource}）：
 * 运行时补 key 无需重启；旧实现 bind 期
 * 布尔快照，与 {@code @Value} 侧来源分叉（application.* 配 key 会出现"客户端
 * 有 key 但网关 503"）。
 */
public final class LlmGateFilter implements HttpFilter {

    private final SymbolSource symbols;

    @Inject
    public LlmGateFilter(SymbolSource symbols) {
        this.symbols = symbols;
    }

    @Override
    public void doFilter(HttpExchange ctx, RouteHandler next) throws Exception {
        // 先判路径（26 个模板，纯内存匹配）：非 LLM 路径跳过级联解析，绝大多数请求零额外开销
        if (!LlmGate.isLlmPath(ctx.path()) || isReady()) {
            next.handle(ctx);
            return;
        }
        ctx.sendJson(503, LlmGate.HELP);
    }

    /** 直连看 provider key；cloud 走 Gateway 时看 BFF token 通道。 */
    private boolean isReady() {
        try {
            String v = symbols.resolve("LLM_API_KEY", null);
            if (v != null && !v.isBlank()) return true;
            String bff = symbols.resolve("agent.cloud.bff.url", "");
            String key = symbols.resolve("agent.cloud.bff.internal-key", "");
            return bff != null && !bff.isBlank() && key != null && !key.isBlank();
        } catch (Exception e) {
            return false;
        }
    }
}
