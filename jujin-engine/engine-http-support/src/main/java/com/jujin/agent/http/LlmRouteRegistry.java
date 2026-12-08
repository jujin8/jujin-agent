package com.jujin.agent.http;

import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.extension.Contribution;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * HTTP 路由的 LLM 依赖登记处。
 *
 * <p>local API 和 cloud internal API 是两个路由面，但 LLM 门控必须共享同一套
 * 路径分类：未配置模型时，依赖模型的端点返回 503，而不是 500 或静默 200。
 * 注册路由时调用 {@link #addLlm} 打标，启动钩子再把最终路由表安装到 {@link LlmGate}。
 *
 * <p>本类是模块装配期的对象，只在 bind/start 阶段使用，不参与请求路径。
 */
public final class LlmRouteRegistry {

    private final Set<String> llmPaths = new LinkedHashSet<>();

    /** 注册一组 LLM 依赖路由，同时记录路径。 */
    public void addLlm(Contribution<Route> routes, Route... additions) {
        for (Route route : additions) {
            llmPaths.add(route.path());
            routes.add(route);
        }
    }

    /** 已登记的 LLM 路径快照。 */
    public Set<String> paths() {
        return Set.copyOf(llmPaths);
    }

    /** 启动钩子：把当前容器的完整路由表 + LLM 路径安装到门控器。 */
    public void install(Container container) {
        var all = container.extension(Route.class).all().stream()
            .map(Route::path)
            .toList();
        LlmGate.install(llmPaths, all);
    }
}
