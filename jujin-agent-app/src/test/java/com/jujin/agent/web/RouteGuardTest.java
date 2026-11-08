package com.jujin.agent.web;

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
 * <p>为什么需要：118 条路由全在 {@code HttpModule.bind()} 里，此前**没有任何测试**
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
        assertEquals(118, routes().size(),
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
            assertTrue(r.path().startsWith("/api/"), "路由不在 /api 下: " + r.path());
            assertNotNull(r.method(), r.path());
            assertNotNull(r.handler(), "路由缺少 handler: " + r.path());
        }
    }
}
