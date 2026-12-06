package com.jujin.agent.cloud.api;

import com.jujin.agent.web.LlmRouteRegistry;
import com.jujin.agent.web.handler.AbilityHandlers;
import com.jujin.agent.web.handler.AnalysisBacktestRunHandlers;
import com.jujin.agent.web.handler.AnalysisBatchRunHandlers;
import com.jujin.agent.web.handler.AnalysisBatchScoresHandlers;
import com.jujin.agent.web.handler.AnalysisDiagnosisHandlers;
import com.jujin.agent.web.handler.AnalysisHistoryHandlers;
import com.jujin.agent.web.handler.AnalysisMemoryHandlers;
import com.jujin.agent.web.handler.AnalysisOpsHandlers;
import com.jujin.agent.web.handler.AnalysisPrecomputeHandlers;
import com.jujin.agent.web.handler.ChatHandlers;
import com.jujin.agent.web.handler.CommandHandlers;
import com.jujin.agent.web.handler.ContentIndexExportHandlers;
import com.jujin.agent.web.handler.ContentIndexHandlers;
import com.jujin.agent.web.handler.DiagnoseCnHandlers;
import com.jujin.agent.web.handler.LedgerHandlers;
import com.jujin.agent.web.handler.MarketHandlers;
import com.jujin.agent.web.handler.MarketQuoteHandlers;
import com.jujin.agent.web.handler.MetricsDebateHandler;
import com.jujin.agent.web.handler.MetricsHandler;
import com.jujin.agent.web.handler.MetricsInvalidationHandler;
import com.jujin.agent.web.handler.MetricsLlmHandler;
import com.jujin.agent.web.handler.MetricsToolFreshnessHandler;
import com.jujin.agent.web.handler.PlaybookHandlers;
import com.jujin.agent.web.handler.PmHandlers;
import com.jujin.agent.web.handler.ProfileHandlers;
import com.jujin.agent.web.handler.ReportHandlers;
import com.jujin.agent.web.handler.RoleHandlers;
import com.jujin.agent.web.handler.RunHandlers;
import com.jujin.agent.web.handler.SessionLifecycleHandlers;
import com.jujin.agent.web.handler.SystemHandlers;
import com.jujin.agent.web.handler.WatchHandlers;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * Cloud 客户端 API 面：BFF 代理的 {@code /internal/v1/*}，覆盖核心客户端能力。
 *
 * <p>刻意不暴露：local 设置/首启、数据采集与回填、美股/港股、诊断回放、站点管理。
 * LLM 依赖端点统一走 {@link LlmRouteRegistry}，未配置 key 时返回 503 + 指引。
 */
public final class CloudClientApiModule implements ModuleEx {

    private final LlmRouteRegistry llmRoutes;

    public CloudClientApiModule(LlmRouteRegistry llmRoutes) {
        this.llmRoutes = llmRoutes;
    }

    @Override
    public void bind(Binder binder) {
        var r = binder.contribute(Route.class);

        // ── 行情 / 搜索 / 板块 / 行情体检 ─────────────────────────
        r.add(Route.get("/internal/v1/quote/{code}", MarketQuoteHandlers.CnQuote.class));
        r.add(Route.get("/internal/v1/quotes/batch", MarketQuoteHandlers.CnBatchQuote.class));
        r.add(Route.get("/internal/v1/quote/{code}/kline", MarketQuoteHandlers.CnKLine.class));
        r.add(Route.get("/internal/v1/cn/indicator/{code}/{name}",
            MarketQuoteHandlers.CnIndicator.class));
        r.add(Route.get("/internal/v1/search", SystemHandlers.Search.class));
        r.add(Route.get("/internal/v1/sectors/trend", CloudSectorHandlers.SectorTrend.class));
        r.add(Route.get("/internal/v1/sectors/acceleration",
            CloudSectorHandlers.SectorAcceleration.class));
        r.add(Route.get("/internal/v1/data/stats", CloudDataHandlers.Stats.class));
        r.add(Route.get("/internal/v1/data/freshness", CloudDataHandlers.Freshness.class));
        r.add(Route.get("/internal/v1/data/sources", SystemHandlers.DataSources.class));
        r.add(Route.get("/internal/v1/datafeed", SystemHandlers.DataFeedInfo.class));

        // ── 用户数据：自选 / 预警 / 持仓 / 画像 / 记忆 ─────────────
        r.add(Route.get("/internal/v1/watchlist/{market}", MarketHandlers.WatchlistGet.class));
        r.add(Route.post("/internal/v1/watchlist/{market}", MarketHandlers.WatchlistSave.class));
        r.add(Route.get("/internal/v1/alerts", MarketHandlers.AlertsList.class));
        r.add(Route.post("/internal/v1/alerts", MarketHandlers.AlertsAdd.class));
        r.add(Route.delete("/internal/v1/alerts", MarketHandlers.AlertsRemove.class));
        r.add(Route.get("/internal/v1/watchlist/overview/{market}",
            AnalysisOpsHandlers.WatchlistOverview.class));
        r.add(Route.get("/internal/v1/portfolio",
            AnalysisOpsHandlers.PortfolioStateRoute.class));
        r.add(Route.get("/internal/v1/pulse/{code}", AnalysisOpsHandlers.Pulse.class));
        r.add(Route.get("/internal/v1/sentiment/{market}", AnalysisOpsHandlers.Sentiment.class));
        r.add(Route.get("/internal/v1/profile", ProfileHandlers.GetProfile.class));
        r.add(Route.put("/internal/v1/profile", ProfileHandlers.PutProfile.class));
        r.add(Route.get("/internal/v1/memory", AnalysisMemoryHandlers.MemoryList.class));
        r.add(Route.get("/internal/v1/memory/{code}", AnalysisMemoryHandlers.MemoryGet.class));
        r.add(Route.delete("/internal/v1/memory/{code}",
            AnalysisMemoryHandlers.MemoryDelete.class));

        // ── 报告 / 账本 / 复盘 / 心法 / 内容索引 ───────────────────
        r.add(Route.get("/internal/v1/reports", ReportHandlers.ListReports.class));
        r.add(Route.get("/internal/v1/reports/{id}", ReportHandlers.GetReport.class));
        r.add(Route.get("/internal/v1/ledger/stats", LedgerHandlers.Stats.class));
        r.add(Route.get("/internal/v1/ledger/roles", LedgerHandlers.RoleVerdicts.class));
        r.add(Route.get("/internal/v1/ledger/pending", LedgerHandlers.Pending.class));
        r.add(Route.get("/internal/v1/pm/{style}", PmHandlers.Dossier.class));
        r.add(Route.get("/internal/v1/playbook", PlaybookHandlers.ListEntries.class));
        r.add(Route.post("/internal/v1/playbook/generate", PlaybookHandlers.Generate.class));
        r.add(Route.post("/internal/v1/playbook/{id}/verify", PlaybookHandlers.Verify.class));
        r.add(Route.post("/internal/v1/playbook/{id}/activate", PlaybookHandlers.Activate.class));
        r.add(Route.post("/internal/v1/playbook/{id}/retire", PlaybookHandlers.Retire.class));
        r.add(Route.get("/internal/v1/content-index/repairs",
            ContentIndexHandlers.Repairs.class));
        r.add(Route.get("/internal/v1/content-index/documents/export",
            ContentIndexExportHandlers.Documents.class));
        r.add(Route.get("/internal/v1/content-index/reports/export",
            ContentIndexExportHandlers.Reports.class));
        r.add(Route.get("/internal/v1/abilities", AbilityHandlers.ListAbilities.class));
        r.add(Route.get("/internal/v1/abilities/{id}/tools",
            AbilityHandlers.AbilityTools.class));
        r.add(Route.get("/internal/v1/roles", RoleHandlers.ListRoles.class));
        r.add(Route.get("/internal/v1/commands", CommandHandlers.ListCommands.class));
        r.add(Route.post("/internal/v1/commands/{id}", CommandHandlers.RunCommand.class));
        r.add(Route.get("/internal/v1/commands/audit", CommandHandlers.Audit.class));

        // ── 长任务：回测 / 批量评分 / 预计算 / 运行状态 ────────────
        r.add(Route.post("/internal/v1/backtest/run",
            AnalysisBacktestRunHandlers.BacktestRun.class));
        r.add(Route.post("/internal/v1/backtest/cancel",
            AnalysisBacktestRunHandlers.CancelBacktest.class));
        r.add(Route.get("/internal/v1/backtest/progress",
            AnalysisBacktestRunHandlers.BacktestProgress.class));
        r.add(Route.get("/internal/v1/backtest/results",
            AnalysisBacktestRunHandlers.BacktestResultsList.class));
        r.add(Route.get("/internal/v1/backtest/results/{runId}",
            AnalysisBacktestRunHandlers.BacktestResultGet.class));
        r.add(Route.get("/internal/v1/backtest/latest",
            AnalysisBacktestRunHandlers.BacktestLatest.class));
        r.add(Route.post("/internal/v1/batch/run", AnalysisBatchRunHandlers.BatchRun.class));
        r.add(Route.get("/internal/v1/batch/status", AnalysisBatchRunHandlers.BatchStatus.class));
        r.add(Route.delete("/internal/v1/batch", AnalysisBatchRunHandlers.BatchStop.class));
        r.add(Route.get("/internal/v1/batch/scores",
            AnalysisBatchScoresHandlers.BatchScores.class));
        r.add(Route.get("/internal/v1/batch/recommendations",
            AnalysisBatchScoresHandlers.BatchRecommendations.class));
        r.add(Route.get("/internal/v1/selection/aigu",
            AnalysisBatchScoresHandlers.AiguSelection.class));
        r.add(Route.get("/internal/v1/strategy/score/{code}",
            AnalysisBatchScoresHandlers.StrategyScore.class));
        r.add(Route.get("/internal/v1/strategy/health", SystemHandlers.StrategyHealth.class));
        r.add(Route.get("/internal/v1/precompute/readiness",
            AnalysisPrecomputeHandlers.PrecomputeReadiness.class));
        r.add(Route.get("/internal/v1/precompute/status",
            AnalysisPrecomputeHandlers.PrecomputeStatus.class));
        r.add(Route.get("/internal/v1/precompute/tech-status",
            AnalysisPrecomputeHandlers.PrecomputeTechStatus.class));
        r.add(Route.post("/internal/v1/precompute/factor",
            AnalysisPrecomputeHandlers.PrecomputeFactor.class));
        r.add(Route.post("/internal/v1/precompute/tech",
            AnalysisPrecomputeHandlers.PrecomputeTech.class));
        r.add(Route.post("/internal/v1/precompute/reset",
            AnalysisPrecomputeHandlers.PrecomputeReset.class));
        r.add(Route.post("/internal/v1/precompute/reset/tech",
            AnalysisPrecomputeHandlers.PrecomputeResetTech.class));
        r.add(Route.get("/internal/v1/runs/{id}", RunHandlers.GetRun.class));
        r.add(Route.post("/internal/v1/runs/{id}/cancel", RunHandlers.CancelRun.class));

        // ── 会话辅助 / 历史 / 统计 ────────────────────────────────
        r.add(Route.get("/internal/v1/sessions/{id}/status",
            SessionLifecycleHandlers.Status.class));
        r.add(Route.post("/internal/v1/sessions/{id}/rewind",
            SessionLifecycleHandlers.Rewind.class));
        r.add(Route.get("/internal/v1/chat/history", ChatHandlers.GetHistory.class));
        r.add(Route.delete("/internal/v1/chat/session", ChatHandlers.ClearSession.class));
        r.add(Route.get("/internal/v1/analysis/stats", SystemHandlers.Stats.class));
        r.add(Route.get("/internal/v1/analysis/latest", SystemHandlers.Latest.class));
        r.add(Route.get("/internal/v1/analysis/history",
            AnalysisHistoryHandlers.HistoryRange.class));
        r.add(Route.get("/internal/v1/analysis/{code}/history",
            DiagnoseCnHandlers.GetDiagnosisHistory.class));
        r.add(Route.get("/internal/v1/analysis/{code}/latest",
            DiagnoseCnHandlers.GetLatestDiagnosis.class));
        r.add(Route.get("/internal/v1/analysis/batch/status",
            DiagnoseCnHandlers.BatchDiagnosisStatus.class));
        r.add(Route.get("/internal/v1/dag", SystemHandlers.Dag.class));
        r.add(Route.get("/internal/v1/health/all", SystemHandlers.FullHealth.class));
        r.add(Route.get("/internal/v1/events/stream", SystemHandlers.SseStream.class));
        r.add(Route.get("/internal/v1/watch", WatchHandlers.Status.class));

        // ── 调度 / 观测 ──────────────────────────────────────────
        r.add(Route.get("/internal/v1/scheduler", SystemHandlers.SchedulerStatus.class));
        r.add(Route.post("/internal/v1/scheduler/{id}/run", SystemHandlers.SchedulerRun.class));
        r.add(Route.get("/internal/v1/scheduler/status",
            SystemHandlers.TaskProgressStatus.class));
        r.add(Route.get("/internal/v1/scheduler/{id}/status",
            SystemHandlers.TaskProgressStatus.class));
        r.add(Route.get("/internal/v1/schedules", SystemHandlers.SchedulesHandler.class));
        r.add(Route.post("/internal/v1/schedules", SystemHandlers.SchedulesHandler.class));
        r.add(Route.post("/internal/v1/schedules/{id}/resume",
            SystemHandlers.SchedulesHandler.class));
        r.add(Route.post("/internal/v1/schedules/{id}/pause", SystemHandlers.PauseSchedule.class));
        r.add(Route.post("/internal/v1/schedules/{id}/run", SystemHandlers.RunSchedule.class));
        r.add(Route.delete("/internal/v1/schedules/{id}",
            SystemHandlers.SchedulesHandler.class));
        r.add(Route.get("/internal/v1/schedules/{id}/runs",
            SystemHandlers.ScheduleRunsHandler.class));
        r.add(Route.get("/internal/v1/metrics", MetricsHandler.class));
        r.add(Route.get("/internal/v1/metrics/tool-freshness",
            MetricsToolFreshnessHandler.class));
        r.add(Route.get("/internal/v1/metrics/llm", MetricsLlmHandler.class));
        r.add(Route.get("/internal/v1/metrics/debate", MetricsDebateHandler.class));
        r.add(Route.get("/internal/v1/metrics/invalidation", MetricsInvalidationHandler.class));

        // ── LLM 依赖端点 ─────────────────────────────────────────
        llmRoutes.addLlm(r,
            Route.get("/internal/v1/analysis/health", SystemHandlers.Health.class),
            Route.get("/internal/v1/analysis/{code}", DiagnoseCnHandlers.Diagnose.class),
            Route.get("/internal/v1/analysis/{code}/stream",
                DiagnoseCnHandlers.DiagnoseStream.class),
            Route.get("/internal/v1/analysis/{code}/trend", DiagnoseCnHandlers.Trend.class),
            Route.get("/internal/v1/analysis/{code}/report", DiagnoseCnHandlers.Report.class),
            Route.post("/internal/v1/analysis/{code}/rerun",
                AnalysisDiagnosisHandlers.ReRun.class),
            Route.get("/internal/v1/analysis/batch/{market}",
                AnalysisDiagnosisHandlers.BatchDiagnose.class),
            Route.get("/internal/v1/compare", AnalysisHistoryHandlers.Compare.class),
            Route.post("/internal/v1/memory/{code}/reflect",
                AnalysisMemoryHandlers.MemoryReflect.class),
            Route.post("/internal/v1/portfolio/execute",
                AnalysisOpsHandlers.PortfolioExecute.class));
    }
}
