package com.jujin.agent.web;

import com.jujin.agent.app.ConfigBootstrap;
import com.jujin.agent.web.event.SseBroadcaster;
import com.jujin.agent.web.handler.*;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * 统一 HTTP 层 — 全仓唯一的 Route 注册点（~100 条端点）。
 *
 * <p>历史缺陷：路由散落在 DataModule（30 条）/AnalysisModule（57 条）/
 * AppModule（13 条）三处，handler 组织 5 种风格并存，LLM 门控双份注册易漂移。
 * 本模块收拢全部路由；LLM 未配置时由 {@link LlmGateFilter} 对白名单路径
 * 统一返回 503（路由只注册真实 handler，不再注册占位路由）。
 */
public final class HttpModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        boolean ready = ConfigBootstrap.resolveApiKey() != null;

        // ── 基础设施绑定 ─────────────────────────────────────
        b.bind(SseBroadcaster.class).to(SseBroadcaster.class);
        b.contribute(HttpFilter.class).add(new LlmGateFilter(ready));

        var r = b.contribute(Route.class);

        // ═══════════════════════════════════════════════════
        // 行情域（原 DataModule 30 条）
        // ═══════════════════════════════════════════════════
        // CN
        r.add(Route.get("/api/quote/{code}", MarketHandlers.CnQuote.class));
        r.add(Route.get("/api/quotes/batch", MarketHandlers.CnBatchQuote.class));
        r.add(Route.get("/api/quote/{code}/kline", MarketHandlers.CnKLine.class));
        r.add(Route.get("/api/screen", MarketHandlers.Screen.class));
        r.add(Route.post("/api/data/collect", MarketHandlers.DataCollect.class));
        r.add(Route.get("/api/data/stats", MarketHandlers.DataStats.class));
        r.add(Route.get("/api/data/freshness", MarketHandlers.DataFreshness.class));
        r.add(Route.get("/api/sectors/trend", MarketHandlers.SectorTrend.class));
        r.add(Route.get("/api/sectors/acceleration", MarketHandlers.SectorAcceleration.class));
        // Alerts
        r.add(Route.get("/api/alerts", MarketHandlers.AlertsList.class));
        r.add(Route.post("/api/alerts", MarketHandlers.AlertsAdd.class));
        r.add(Route.get("/api/alerts/remove", MarketHandlers.AlertsRemove.class));
        // Watchlist
        r.add(Route.get("/api/watchlist/{market}", MarketHandlers.WatchlistGet.class));
        r.add(Route.post("/api/watchlist/{market}", MarketHandlers.WatchlistSave.class));
        // US
        r.add(Route.get("/api/us/quote/{ticker}", MarketHandlers.UsQuote.class));
        r.add(Route.get("/api/us/quotes/batch", MarketHandlers.UsBatchQuote.class));
        r.add(Route.get("/api/us/watchlist", MarketHandlers.UsWatchlist.class));
        r.add(Route.get("/api/us/kline/{ticker}", MarketHandlers.UsKLine.class));
        r.add(Route.get("/api/us/indicator/{ticker}/{name}", MarketHandlers.UsIndicator.class));
        // HK
        r.add(Route.get("/api/hk/quote/{code}", MarketHandlers.HkQuote.class));
        r.add(Route.get("/api/hk/quotes/batch", MarketHandlers.HkBatchQuote.class));
        r.add(Route.get("/api/hk/watchlist", MarketHandlers.HkWatchlist.class));
        r.add(Route.get("/api/hk/kline/{code}", MarketHandlers.HkKLine.class));
        r.add(Route.get("/api/hk/indicator/{code}/{name}", MarketHandlers.HkIndicator.class));
        // CN indicator
        r.add(Route.get("/api/cn/indicator/{code}/{name}", MarketHandlers.CnIndicator.class));
        // Data backfill + readiness
        r.add(Route.post("/api/data/backfill", MarketHandlers.BackfillStart.class));
        r.add(Route.get("/api/data/backfill/progress", MarketHandlers.BackfillStatus.class));
        r.add(Route.delete("/api/data/backfill", MarketHandlers.BackfillStop.class));
        r.add(Route.get("/api/data/readiness", MarketHandlers.ReadinessStatus.class));

        // ═══════════════════════════════════════════════════
        // 诊断/量化/运维 — 无 LLM 依赖（原 AnalysisModule 常驻段）
        // ═══════════════════════════════════════════════════
        // Search
        r.add(Route.get("/api/search", SystemHandlers.Search.class));
        // Memory API
        r.add(Route.get("/api/memory", AnalysisMemoryHandlers.MemoryList.class));
        r.add(Route.get("/api/memory/{code}", AnalysisMemoryHandlers.MemoryGet.class));
        r.add(Route.delete("/api/memory/{code}", AnalysisMemoryHandlers.MemoryDelete.class));
        // History
        r.add(Route.get("/api/analysis/{code}/history", AnalysisCnDiagnosisHandlers.GetDiagnosisHistory.class));
        r.add(Route.get("/api/analysis/history", AnalysisHistoryHandlers.HistoryRange.class));
        // Latest diagnosis + batch status（纯 store 读，无 LLM 依赖）
        r.add(Route.get("/api/analysis/{code}/latest", AnalysisCnDiagnosisHandlers.GetLatestDiagnosis.class));
        r.add(Route.post("/api/analysis/batch/status", AnalysisCnDiagnosisHandlers.BatchDiagnosisStatus.class));
        // System
        r.add(Route.get("/api/analysis/stats", SystemHandlers.Stats.class));
        r.add(Route.get("/api/analysis/latest", SystemHandlers.Latest.class));
        r.add(Route.get("/api/health/all", SystemHandlers.FullHealth.class));
        // DataFeed 健康（纯 DataFeed 读，无 LLM 依赖）
        r.add(Route.get("/api/datafeed", SystemHandlers.DataFeedInfo.class));
        // Sentiment / Pulse / Watchlist overview
        r.add(Route.get("/api/sentiment/{market}", AnalysisOpsHandlers.Sentiment.class));
        r.add(Route.get("/api/pulse/{code}", AnalysisOpsHandlers.Pulse.class));
        r.add(Route.get("/api/watchlist/overview/{market}", AnalysisOpsHandlers.WatchlistOverview.class));
        // Portfolio (read-only)
        r.add(Route.get("/api/portfolio", AnalysisOpsHandlers.PortfolioStateRoute.class));
        // Batch scoring / precompute / backtest orchestration
        r.add(Route.post("/api/batch/run", AnalysisBatchHandlers.BatchRun.class));
        r.add(Route.get("/api/batch/status", AnalysisBatchHandlers.BatchStatus.class));
        r.add(Route.get("/api/batch/scores", AnalysisBatchHandlers.BatchScores.class));
        r.add(Route.delete("/api/batch", AnalysisBatchHandlers.BatchStop.class));
        r.add(Route.get("/api/batch/recommendations", AnalysisBatchHandlers.BatchRecommendations.class));
        r.add(Route.get("/api/strategy/score/{code}", AnalysisBatchHandlers.StrategyScore.class));
        r.add(Route.get("/api/strategy/health", SystemHandlers.StrategyHealth.class));
        r.add(Route.get("/api/precompute/readiness", AnalysisBatchHandlers.PrecomputeReadiness.class));
        r.add(Route.get("/api/precompute/status", AnalysisBatchHandlers.PrecomputeStatus.class));
        r.add(Route.get("/api/precompute/tech-status", AnalysisBatchHandlers.PrecomputeTechStatus.class));
        r.add(Route.post("/api/precompute/factor", AnalysisBatchHandlers.PrecomputeFactor.class));
        r.add(Route.post("/api/precompute/tech", AnalysisBatchHandlers.PrecomputeTech.class));
        r.add(Route.post("/api/precompute/reset", AnalysisBatchHandlers.PrecomputeReset.class));
        r.add(Route.post("/api/precompute/reset/tech", AnalysisBatchHandlers.PrecomputeResetTech.class));
        r.add(Route.post("/api/backtest/run", AnalysisBatchHandlers.BacktestRun.class));
        r.add(Route.get("/api/backtest/progress", AnalysisBatchHandlers.BacktestProgress.class));
        r.add(Route.get("/api/backtest/results", AnalysisBatchHandlers.BacktestResultsList.class));
        r.add(Route.get("/api/backtest/results/{runId}", AnalysisBatchHandlers.BacktestResultGet.class));
        r.add(Route.get("/api/backtest/latest", AnalysisBatchHandlers.BacktestLatest.class));

        // ═══════════════════════════════════════════════════
        // LLM 依赖端点（未配置 LLM 时由 LlmGateFilter 返回 503）
        // ═══════════════════════════════════════════════════
        if (ready) {
            // DAG + Health
            r.add(Route.get("/api/dag", SystemHandlers.Dag.class));
            r.add(Route.get("/api/analysis/health", SystemHandlers.Health.class));
            // Diagnosis — CN
            r.add(Route.get("/api/analysis/{code}", AnalysisCnDiagnosisHandlers.Diagnose.class));
            r.add(Route.get("/api/analysis/{code}/stream", AnalysisCnDiagnosisHandlers.DiagnoseStream.class));
            r.add(Route.get("/api/analysis/{code}/trend", AnalysisCnDiagnosisHandlers.Trend.class));
            r.add(Route.get("/api/analysis/{code}/report", AnalysisCnDiagnosisHandlers.Report.class));
            r.add(Route.post("/api/analysis/{code}/rerun", AnalysisDiagnosisHandlers.ReRun.class));
            // Diagnosis — US / HK
            r.add(Route.get("/api/us/analysis/{ticker}", AnalysisMarketHandlers.UsDiagnose.class));
            r.add(Route.get("/api/us/analysis/{ticker}/stream", AnalysisMarketHandlers.UsDiagnoseStream.class));
            r.add(Route.get("/api/hk/analysis/{code}", AnalysisMarketHandlers.HkDiagnose.class));
            r.add(Route.get("/api/hk/analysis/{code}/stream", AnalysisMarketHandlers.HkDiagnoseStream.class));
            // Batch / Compare
            r.add(Route.get("/api/analysis/batch/{market}", AnalysisDiagnosisHandlers.BatchDiagnose.class));
            r.add(Route.get("/api/compare", AnalysisHistoryHandlers.Compare.class));
            // Backtest (LLM replay)
            r.add(Route.get("/api/backtest/{code}", AnalysisBacktestHandlers.Backtest.class));
            r.add(Route.get("/api/backtest/batch/{market}", AnalysisBacktestHandlers.BatchBacktest.class));
            r.add(Route.get("/api/backtest/batch/{market}/csv", AnalysisBacktestHandlers.BatchBacktestCsv.class));
            // Portfolio execute + Memory reflect
            r.add(Route.post("/api/portfolio/execute", AnalysisOpsHandlers.PortfolioExecute.class));
            r.add(Route.post("/api/memory/{code}/reflect", AnalysisMemoryHandlers.MemoryReflect.class));
        }

        // ═══════════════════════════════════════════════════
        // 画像 / 聊天 / 指标 / 事件流 / 调度
        // ═══════════════════════════════════════════════════
        // Profile（不依赖 LLM）
        r.add(Route.get("/api/profile", ProfileHandlers.GetProfile.class));
        r.add(Route.put("/api/profile", ProfileHandlers.PutProfile.class));
        r.add(Route.post("/api/profile/guidance/start", ProfileHandlers.StartGuidance.class));
        r.add(Route.post("/api/profile/guidance/answer", ProfileHandlers.AnswerGuidance.class));
        r.add(Route.post("/api/profile/guidance/confirm", ProfileHandlers.ConfirmProfile.class));
        // Chat（LLM 依赖 — 未配置时 LlmGateFilter 返回 503）
        if (ready) {
            r.add(Route.post("/api/chat", ChatHandlers.SendMessage.class));
            r.add(Route.get("/api/chat/history", ChatHandlers.GetHistory.class));
            r.add(Route.delete("/api/chat/session", ChatHandlers.ClearSession.class));
        }
        // Metrics
        r.add(Route.get("/api/metrics", MetricsHandler.class));
        // SSE event stream
        r.add(Route.get("/api/events/stream", SystemHandlers.SseStream.class));
        // Scheduler（不依赖 LLM — ScheduleManager 常驻绑定）
        r.add(Route.get("/api/scheduler", SystemHandlers.SchedulerStatus.class));
        r.add(Route.post("/api/scheduler/{id}/run", SystemHandlers.SchedulerRun.class));
    }
}
