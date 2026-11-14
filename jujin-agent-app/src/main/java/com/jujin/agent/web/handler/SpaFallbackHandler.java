package com.jujin.agent.web.handler;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 单端口 SPA fallthrough —— 前端 history 路由（如 /reports）没有对应后端 API 时，
 * 返回 {@code frontend/index.html}，让 Vue Router 接管。
 *
 * <p>只接管“导航路径”：{@code /api/**} 永远返回 JSON 404，带扩展名的静态资源
 * 也不回退成 HTML。静态资源本身仍由 {@code StaticResourceMount} 先服务。
 */
public final class SpaFallbackHandler implements RouteHandler {

    private static final String INDEX = "frontend/index.html";

    /**
     * 与 {@code jujin-agent-frontend/src/router/index.ts} 的 history 路由一致。
     * 路由表使用显式路径而不是根 wildcard：Freeway 的 RouteIndex 不允许根节点
     * 同时存在 literal 子节点和 wildcard（启动即失败），显式列表也更容易审计。
     */
    public static final java.util.List<String> PATHS = java.util.List.of(
        "/chat", "/backtest", "/batch", "/sector", "/reports", "/reports/saved",
        "/content-index", "/settings");

    @Override
    public void handle(HttpExchange ctx) throws Exception {
        String path = ctx.path() == null ? "" : ctx.path();
        if (!navigation(path)) {
            ctx.sendJson(404, Map.of("error", "Not Found"));
            return;
        }
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(INDEX)) {
            if (in == null) {
                // 后端-only 构建（-DskipFrontend=true）没有前端产物：明确 404，
                // 不要让运维误以为“路由已经通了但页面白屏”。
                ctx.sendJson(404, Map.of("error", "frontend not built"));
                return;
            }
            byte[] bytes = in.readAllBytes();
            ctx.setStatus(200)
                .setHeader("Content-Type", "text/html; charset=utf-8")
                .setHeader("Cache-Control", "no-cache")
                .body(bytes);
        }
    }

    /** 是否是应交给前端 router 的导航路径。 */
    static boolean navigation(String path) {
        if (path == null || path.isBlank() || "/".equals(path)) return false;
        if (path.startsWith("/api/") || "/api".equals(path)) return false;
        if (path.startsWith("/assets/")) return false;
        int slash = path.lastIndexOf('/');
        String leaf = slash < 0 ? path : path.substring(slash + 1);
        return !leaf.contains(".");
    }
}
