package com.jujin.agent.cloud.http;

import com.jujin.agent.http.LlmRouteRegistry;
import com.jujin.agent.http.handlers.profile.AbilityHandlers;
import com.jujin.agent.http.handlers.analysis.AnalysisDiagnosisHandlers;
import com.jujin.agent.http.handlers.analysis.AnalysisHistoryHandlers;
import com.jujin.agent.http.handlers.analysis.AnalysisMemoryHandlers;
import com.jujin.agent.http.handlers.analysis.AnalysisOpsHandlers;
import com.jujin.agent.http.handler.ChatHandlers;
import com.jujin.agent.http.handlers.runtime.CommandHandlers;
import com.jujin.agent.http.handlers.content.ContentIndexExportHandlers;
import com.jujin.agent.http.handlers.content.ContentIndexHandlers;
import com.jujin.agent.http.handler.DiagnoseCnHandlers;
import com.jujin.agent.http.handlers.ledger.LedgerHandlers;
import com.jujin.agent.http.handlers.market.MarketHandlers;
import com.jujin.agent.http.handlers.market.MarketQuoteHandlers;
import com.jujin.agent.http.handlers.metrics.MetricsDebateHandler;
import com.jujin.agent.http.handlers.metrics.MetricsHandler;
import com.jujin.agent.http.handlers.metrics.MetricsInvalidationHandler;
import com.jujin.agent.http.handlers.metrics.MetricsLlmHandler;
import com.jujin.agent.http.handlers.metrics.MetricsToolFreshnessHandler;
import com.jujin.agent.http.handlers.profile.PlaybookHandlers;
import com.jujin.agent.http.handlers.profile.PmHandlers;
import com.jujin.agent.http.handlers.profile.ProfileHandlers;
import com.jujin.agent.http.handlers.profile.ReportHandlers;
import com.jujin.agent.http.handlers.profile.RoleHandlers;
import com.jujin.agent.http.handlers.runtime.RunHandlers;
import com.jujin.agent.http.handler.SessionLifecycleHandlers;
import com.jujin.agent.http.handlers.runtime.SystemHandlers;
import com.jujin.agent.http.handlers.market.WatchHandlers;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * Cloud 客户端 API 面：BFF 代理的 {@code /internal/v1/*}，覆盖核心客户端能力。
 *
 * <p>刻意不暴露：local 设置/首启、数据采集与回填、美股/港股、诊断回放、站点管理。
 * LLM 依赖端点统一走 {@link LlmRouteRegistry}，未配置 key 时返回 503 + 指引。
 */
public final class CloudClientHttpModule implements ModuleEx {

    private final LlmRouteRegistry llmRoutes;

    public CloudClientHttpModule(LlmRouteRegistry llmRoutes) {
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

        // ── 运行状态（诊断长任务） ────────────────────────────────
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
        // 运维/全局端点：当前无 RBAC，安全边界是「BFF 白名单拒绝 + 私网直连」。
        // BFF 的 BffProxyRoutes.DENIED 已挡住 scheduler*/metrics*/health-all；
        // 不要把这里的路由加入 BFF 白名单，除非先补账户级授权。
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
        r.add(Route.get("/internal/v1/metrics/storage", CloudStorageStatsHandler.class));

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
                AnalysisMemoryHandlers.MemoryReflect.class));
    }
}
