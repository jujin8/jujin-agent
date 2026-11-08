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

    /**
     * LLM 依赖路径 —— **先有字符串表，再派生匹配器**。
     *
     * <p>为什么保留字符串形式：路由守护测试要做**双向**比对
     * （白名单 → 是否有对应路由），而 {@link PathPattern} 不暴露原始模板串。
     * 拆成表 + 派生，既让测试能比，也让"表里加了但路由没注册"这种陈条可被抓到。
     *
     * <p>注意：{@code /api/chat/history} 与 {@code /api/chat/session} **不在**此列 ——
     * 它们只读/写会话事件流，不调模型。误放进来会让"未配 key 时历史也 503"。
     */
    private static final List<String> LLM_PATH_STRINGS = List.of(
        // Chat（AppModule 原 503 清单）
        "/api/chat",
        // 异步一轮：同样要 LLM，也必须走同一道闸
        //（漏了它 → 没配 key 时 async 端点会 500 而不是 503+配置指引；
        //  启动守卫会把这种情况直接拦在启动阶段，这正是它的价值）
        "/api/chat/async",
        // Analysis（AnalysisModule 原 503 清单）
        "/api/analysis/health",
        "/api/analysis/{code}",
        "/api/analysis/{code}/stream",
        "/api/analysis/{code}/trend",
        "/api/analysis/{code}/report",
        "/api/us/analysis/{ticker}",
        "/api/us/analysis/{ticker}/stream",
        "/api/hk/analysis/{code}",
        "/api/hk/analysis/{code}/stream",
        "/api/compare",
        "/api/backtest/{code}",
        "/api/backtest/batch/{market}",
        "/api/backtest/batch/{market}/csv",
        "/api/analysis/{code}/rerun",
        "/api/analysis/batch/{market}",
        "/api/memory/{code}/reflect",
        "/api/portfolio/execute");

    /** LLM 依赖路径（PathPattern 模板，{code} 等占位符按段匹配）。 */
    private static final List<PathPattern> LLM_PATHS =
        LLM_PATH_STRINGS.stream().map(PathPattern::new).toList();

    /** 白名单原文（只读；供 {@code RouteGuardTest} 做双向比对）。 */
    static List<String> llmPathStrings() {
        return LLM_PATH_STRINGS;
    }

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
