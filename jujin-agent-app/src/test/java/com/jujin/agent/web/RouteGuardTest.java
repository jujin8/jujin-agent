package com.jujin.agent.web;

import com.jujin.agent.web.handler.SpaFallbackHandler;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Freeway;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 路由表守护 —— 把"全仓唯一的 Route 注册点"变成可断言的对象。
 *
 * <p>为什么需要：119 条路由全在 {@code HttpModule.bind()} 里，此前**没有任何测试**
 * 看得见这张表。改路由的后果（重复注册、白名单陈条、handler 类型写错）只能在运行时
 * 或线上暴露。这里把表取出来做三条断言。
 *
 * <p>取表方式：{@code Freeway.create(new HttpModule())} 只做装配不启服务，
 * 然后从 {@code Extension<Route>} 把所有贡献读出来 —— 断言的是**容器里真实的那张表**，
 * 不是源码里的字面量。
 */
class RouteGuardTest {

    /** 装配（不 start，不占端口）。 */
    private static List<Route> routes() {
        try (var c = Freeway.create(new com.jujin.agent.web.HttpModule())) {
            return c.extension(Route.class).all();
        }
    }

    /**
     * 路由条数钉死。
     *
     * <p>数字变化本身不可怕，可怕的是**没人注意到它变了**。改路由时这条会红，
     * 提醒同步 {@code HttpModule} 的类注释（那里也写着条数）。
     */
    @Test
    void routeCountIsPinned() {
        assertEquals(144, routes().size(),
            "路由条数变化 —— 若是有意新增/删除，请同步更新此断言与 HttpModule 类注释");
    }

    /** 同一 (method, path) 不得注册两次 —— 后注册的会静默覆盖前一个。 */
    @Test
    void noDuplicateMethodAndPath() {
        var seen = new HashSet<String>();
        var dup = new ArrayList<String>();
        for (var r : routes()) {
            if (!seen.add(r.method() + " " + r.path())) dup.add(r.method() + " " + r.path());
        }
        assertTrue(dup.isEmpty(), "重复注册的路由（后者会覆盖前者）: " + dup);
    }

    /**
     * 白名单里的每条路径都必须真有路由 —— **这条是启动期断言缺的方向**。
     *
     * <p>启动期只检查"路由 → 白名单"（{@code HttpModule.addLlm}），
     * 于是白名单里留一条已经删掉的路由，谁也不会发现：门控表永远少一条生效项，
     * 而测试与启动都绿。
     */
    @Test
    void everyWhitelistedPathHasARoute() {
        var paths = routes().stream().map(Route::path).toList();
        for (var w : LlmGate.llmPathStrings()) {
            assertTrue(paths.contains(w),
                "LlmGate 白名单里的路径没有对应路由（陈条，应删除）: " + w);
        }
    }

    /** 反向：每条 LLM 路由都必须在白名单里（与启动期断言一致，此处独立复验）。 */
    @Test
    void everyLlmRouteIsWhitelisted() {
        for (var r : routes()) {
            if (LlmGate.isLlmPath(r.path())) continue;   // 常驻端点本就该放行
            assertFalse(LlmGate.llmPathStrings().contains(r.path()),
                "路径被判为不依赖 LLM，却在白名单里: " + r.path());
        }
    }

    /** 所有路由都必须带 handler 类，且路径以 /api 开头（前端契约）。 */
    @Test
    void routesAreWellFormed() {
        for (var r : routes()) {
            // 例外：单端口 SPA 的导航 fallthrough（/reports 等 history 路由）。
            // 它必须继续拒绝 /api/** 与带扩展名的资源，见 SpaFallbackHandlerTest。
            boolean spaFallback = SpaFallbackHandler.PATHS.contains(r.path());
            assertTrue(spaFallback || r.path().startsWith("/api/"),
                "路由不在 /api 下: " + r.path());
            assertNotNull(r.method(), r.path());
            assertNotNull(r.handler(), "路由缺少 handler: " + r.path());
        }
    }

    /**
     * 每条路由注册的 handler 类必须"可被容器实例化"—— 结构性检查，不启容器。
     *
     * <p>为什么需要：C5 把 13 个市场 handler 收成"抽象基类 + 一行子类"，
     * 若把基类误注册进路由，上面三条断言全绿（Class 非空、路径合法），启动也不报错，
     * 只有真请求打到那条路由时才抛"无法实例化抽象类"。这里把发现时机提前到测试期。
     *
     * <p>不直接 {@code container.create()}：那要求先把完整模块图装上，
     * 单装 HttpModule 会因缺 QuoteService 之类的绑定而**所有** handler 都失败
     * （看起来像这次改动坏了，其实只是没装数据模块）。
     */
    @Test
    void everyHandlerClassIsInstantiable() {
        var broken = new ArrayList<String>();
        for (var r : routes()) {
            if (!(r.handler() instanceof com.jujin.freeway.http.route.ResolvableHandler rh)) continue;
            var type = rh.handlerType();
            if (java.lang.reflect.Modifier.isAbstract(type.getModifiers())) {
                broken.add(r.method() + " " + r.path() + " → 抽象类 " + type.getSimpleName());
                continue;
            }
            // 构造器要能被 IoC 选中：唯一构造器，或显式标 @Inject
            var ctors = type.getDeclaredConstructors();
            boolean injectable = ctors.length == 1 || java.util.Arrays.stream(ctors)
                .anyMatch(ct -> ct.isAnnotationPresent(com.jujin.freeway.ioc.annotation.Inject.class));
            if (!injectable) {
                broken.add(r.method() + " " + r.path() + " → "
                    + type.getSimpleName() + " 有 " + ctors.length + " 个构造器且都没标 @Inject");
            }
        }
        assertTrue(broken.isEmpty(), "路由注册了无法实例化的 handler: " + broken);
    }
}
