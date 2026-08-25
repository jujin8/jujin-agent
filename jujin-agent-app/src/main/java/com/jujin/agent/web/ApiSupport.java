package com.jujin.agent.web;

import com.jujin.freeway.http.HttpContext;

/**
 * 统一 HTTP handler 辅助 — 参数解析与错误响应。
 *
 * <p>原散落在 {@code DataUtils}（数据模块）与各 handler 中的 HTTP 参数解析
 * 收敛于此，数据模块不再依赖 freeway-http。业务校验失败用 {@link ApiException}
 * 抛出，由全局 ErrorHandler 统一映射，不在 handler 内手写错误体。
 */
public final class ApiSupport {

    private ApiSupport() {}

    /** Read a path variable as a nullable string. */
    public static String pathVar(HttpContext ctx, String name) {
        return ctx.pathVar(name).orElse(null);
    }

    /** Read a query parameter as a nullable string. */
    public static String queryParam(HttpContext ctx, String name) {
        return ctx.queryParam(name).orElse(null);
    }

    /** Read a query parameter with a default value. */
    public static String queryParam(HttpContext ctx, String name, String def) {
        return ctx.queryParam(name).filter(v -> !v.isBlank()).orElse(def);
    }

    /** Parse int query parameter with default. */
    public static int intParam(HttpContext ctx, String name, int def) {
        String v = queryParam(ctx, name);
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return def; }
    }

    /** Parse double query parameter with default. */
    public static double dblParam(HttpContext ctx, String name, double def) {
        String v = queryParam(ctx, name);
        if (v == null || v.isBlank()) return def;
        try { return Double.parseDouble(v); } catch (NumberFormatException e) { return def; }
    }

    /** 业务校验失败 — 抛 400（统一错误响应，不泄漏内部信息）。 */
    public static ApiException badRequest(String message) {
        return new ApiException(400, message);
    }

    /** 资源不存在 — 抛 404。 */
    public static ApiException notFound(String message) {
        return new ApiException(404, message);
    }

    /** 状态冲突（任务已在运行等）— 抛 409。 */
    public static ApiException conflict(String message) {
        return new ApiException(409, message);
    }
}
