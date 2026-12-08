package com.jujin.agent.http;

import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.agent.http.support.SseBroadcaster;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;

/**
 * HTTP 路由面的公共基座：账户上下文、SSE 广播器、LLM 门控和路由分类安装。
 *
 * <p>本模块不注册任何业务 Route。local 的 {@link HttpModule} 和 cloud 的
 * internal API 模块各自注册自己的路由，但共用这里的基础设施。
 */
public final class WebSupportModule implements ModuleEx {

    private final LlmRouteRegistry llmRoutes = new LlmRouteRegistry();

    /** 路由模块在 bind 阶段用它登记 LLM 依赖路径。 */
    public LlmRouteRegistry llmRoutes() {
        return llmRoutes;
    }

    @Override
    public void bind(Binder binder) {
        binder.bind(SseBroadcaster.class).to(SseBroadcaster.class);
        // Handler 取账户的唯一入口：只认 RequestContext，不认 accounts.current()
        binder.bind(RequestAccounts.class).to(RequestAccounts.class);
        binder.bind(LlmRouteRegistry.class).to(container -> llmRoutes);
        // 过滤器由容器延迟实例化（@Inject SymbolSource），就绪态每次请求现算
        binder.contribute(HttpFilter.class).addDeferred(LlmGateFilter.class);
        binder.contribute(RuntimeHook.class).add(
            "web.llm-gate",
            container -> llmRoutes.install(container));
    }
}
