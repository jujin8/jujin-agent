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
        "help", "Set env: LLM_API_KEY, LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL");

    /** LLM 依赖路径（PathPattern 模板，{code} 等占位符按段匹配）。 */
    private static final List<PathPattern> LLM_PATHS = List.of(
        // Chat（AppModule 原 503 清单）
        new PathPattern("/api/chat"),
        new PathPattern("/api/chat/history"),
        new PathPattern("/api/chat/session"),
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
        new PathPattern("/api/datafeed"),
        new PathPattern("/api/backtest/{code}"),
        new PathPattern("/api/backtest/batch/{market}"),
        new PathPattern("/api/backtest/batch/{market}/csv"),
        new PathPattern("/api/analysis/{code}/rerun"),
        new PathPattern("/api/analysis/batch/{market}"),
        new PathPattern("/api/memory/{code}/reflect"),
        new PathPattern("/api/portfolio/execute"),
        new PathPattern("/api/dag")
    );

    /** 判断请求路径是否依赖 LLM。 */
    public static boolean isLlmPath(String path) {
        for (var p : LLM_PATHS) {
            if (p.match(path) != null) return true;
        }
        return false;
    }
}
