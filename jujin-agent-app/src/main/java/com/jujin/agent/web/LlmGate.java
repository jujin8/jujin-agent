package com.jujin.agent.web;

import com.jujin.freeway.http.route.PathPattern;

import java.util.List;
import java.util.Map;

/**
 * LLM 门控 — 单一路径清单 + 帮助文案。
 *
 * <p>历史缺陷：LLM 未配置时 AnalysisModule/AppModule 各自注册 503 占位路由，
 * 两份路径清单 + 两份文案极易漂移。现在路由只注册一次（真实 handler），
 * 未就绪时由 {@link LlmGateFilter} 按本类白名单短路返回 503。
 */
public final class LlmGate {

    private LlmGate() {}

    /** 统一帮助文案 — 未配置 LLM 时的 503 响应体。 */
    public static final Map<String, Object> HELP = Map.of(
        "error", "LLM not configured",
        "help", "Set env: LLM_API_KEY (or DEEPSEEK_API_KEY), LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL, LLM_BACKUP_URL");

    /** LLM 依赖路径（PathPattern 模板，{code} 等占位符按段匹配）。 */
    private static final List<PathPattern> LLM_PATHS = List.of(
        // Chat（AppModule 原 503 清单）
        new PathPattern("/api/chat"),
        // 异步一轮：同样要 LLM，也必须走同一道闸
        //（漏了它 → 没配 key 时 async 端点会 500 而不是 503+配置指引；
        //  启动守卫会把这种情况直接拦在启动阶段，这正是它的价值）
        new PathPattern("/api/chat/async"),
        // 注意：/api/chat/history 与 /api/chat/session **不在**此列 ——
        // 它们只读/写会话事件流，不调模型。误放进白名单会让"未配 key 时历史也 503"。
        // Analysis（AnalysisModule 原 503 清单）
        new PathPattern("/api/analysis/health"),
        new PathPattern("/api/analysis/{code}"),
        new PathPattern("/api/analysis/{code}/stream"),
        new PathPattern("/api/analysis/{code}/trend"),
        new PathPattern("/api/analysis/{code}/report"),
        new PathPattern("/api/us/analysis/{ticker}"),
        new PathPattern("/api/us/analysis/{ticker}/stream"),
        new PathPattern("/api/hk/analysis/{code}"),
        new PathPattern("/api/hk/analysis/{code}/stream"),
        new PathPattern("/api/compare"),
        new PathPattern("/api/backtest/{code}"),
        new PathPattern("/api/backtest/batch/{market}"),
        new PathPattern("/api/backtest/batch/{market}/csv"),
        new PathPattern("/api/analysis/{code}/rerun"),
        new PathPattern("/api/analysis/batch/{market}"),
        new PathPattern("/api/memory/{code}/reflect"),
        new PathPattern("/api/portfolio/execute")
    );

    /**
     * 常驻端点（不依赖 LLM，HttpModule 恒注册）— 命中即放行。
     *
     * <p>修复：参数模板（/api/analysis/{code}、/api/backtest/{code}、
     * /api/analysis/batch/{market}）会误匹配这些静态路径，LLM 未配置时把
     * history/stats/latest/progress/results/batch-status 全部打成 503 —
     * 而 POST /api/backtest/run 常驻可跑，导致 CLI/前端轮询进度全挂。
     */
    private static final java.util.Set<String> LLM_FREE_PATHS = java.util.Set.of(
        "/api/analysis/history",
        "/api/analysis/stats",
        "/api/analysis/latest",
        "/api/backtest/run",
        "/api/backtest/progress",
        "/api/backtest/results",
        "/api/backtest/latest",
        "/api/analysis/batch/status"
    );

    /** 判断请求路径是否依赖 LLM。静态常驻端点优先放行。 */
    public static boolean isLlmPath(String path) {
        String p = normalize(path);
        if (p != null && LLM_FREE_PATHS.contains(p)) return false;
        for (var pattern : LLM_PATHS) {
            if (pattern.match(p) != null) return true;
        }
        return false;
    }

    /** 去尾斜杠（/api/analysis/history/ 与无斜杠同义），防精确表被变体穿透。 */
    private static String normalize(String path) {
        if (path == null) return null;
        while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return path;
    }
}
