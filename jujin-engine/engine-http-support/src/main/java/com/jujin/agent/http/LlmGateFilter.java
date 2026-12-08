package com.jujin.agent.http;

import com.jujin.agent.llm.LlmCredentialSource;
import com.jujin.agent.runtime.config.HostProfile;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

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

    private final LlmCredentialSource credentials;
    private final HostProfile host;

    @Inject
    public LlmGateFilter(LlmCredentialSource credentials, HostProfile host) {
        this.credentials = credentials;
        this.host = host;
    }

    /** Test/lightweight default; production composition binds a HostProfile. */
    public LlmGateFilter(LlmCredentialSource credentials) {
        this(credentials, HostProfile.local());
    }

    @Override
    public void doFilter(HttpExchange ctx, RouteHandler next) throws Exception {
        // 先判路径（26 个模板，纯内存匹配）：非 LLM 路径跳过级联解析，绝大多数请求零额外开销
        if (!LlmGate.isLlmPath(ctx.path()) || isReady()) {
            next.handle(ctx);
            return;
        }
        ctx.sendJson(503, LlmGate.help(host.isLocal()));
    }

    /**
     * 所有 profile 都要求 Agent 自己持有 provider key。
     *
     * <p>按**当前请求账户**解析（账户 key 优先、未配置回落全局）：账户只配了自己的 key
     * 时也必须放行，否则设置页刚保存就被门控挡住。
     */
    private boolean isReady() {
        try {
            String account = RequestContext.current()
                .map(com.jujin.agent.runtime.identity.RequestAccount::accountId)
                .orElse(null);
            String v = credentials.resolve(account);
            return v != null && !v.isBlank();
        } catch (Exception e) {
            return false;
        }
    }
}
