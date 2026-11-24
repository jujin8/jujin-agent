package com.jujin.agent.web;

import com.jujin.agent.web.support.SseBroadcaster;
import com.jujin.agent.web.handler.*;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.extension.Contribution;

/**
 * 统一 HTTP 层 — 全仓唯一的 Route 注册点（160 条端点 / 151 个唯一路径）。
 *
 * <p>数字不再写"约"：这类注释一旦漂移就没人信，而不写准数又等于没写。
 * 改动路由时请同步这里（{@code Route.get/post/put/delete(} 的出现次数即条数）。
 *
 * <p>历史缺陷：路由散落在 DataModule（30 条）/AnalysisModule（57 条）/
 * AppModule（13 条）三处，handler 组织 5 种风格并存，LLM 门控双份注册易漂移。
 * 本模块收拢全部路由；LLM 未配置时由 {@link com.jujin.agent.web.LlmGateFilter}
 * 对白名单路径统一返回 503。
 *
 * <p>全部路由恒注册（freeway 1.5.3 起 handler 在启动期全部实例化、fail-fast；
 * 未就绪请求由过滤器短路）；LLM 依赖段经 {@link #addLlm} 注册——
 * 启动期断言路径已列入 {@code LlmGate} 白名单，双清单漂移直接启动失败而非静默漏网。
 */
public final class HttpModule implements ModuleEx {

    /** addLlm 注册过的路径（只读；供守护测试安装门控清单，与启动钩子同源）。 */
    public java.util.Set<String> llmRoutePaths() { return java.util.Set.copyOf(llmPaths); }

    /** addLlm 注册过的路径（每次 bind 重算，供启动钩子安装门控清单）。 */
    private final java.util.Set<String> llmPaths = new java.util.LinkedHashSet<>();

    @Override
    public void bind(Binder b) {
        llmPaths.clear();
        // ── 基础设施绑定 ─────────────────────────────────────
        b.bind(SseBroadcaster.class).to(SseBroadcaster.class);
        // Handler 取账户的唯一入口：只认 RequestContext，不认 accounts.current()
        b.bind(com.jujin.agent.web.support.RequestAccounts.class)
            .to(com.jujin.agent.web.support.RequestAccounts.class);
        // 过滤器由容器延迟实例化（@Inject SymbolSource），就绪态每次请求现算
        b.contribute(HttpFilter.class).addDeferred(LlmGateFilter.class);

        var r = b.contribute(Route.class);

        // ═══════════════════════════════════════════════════
        // 行情域（原 DataModule 30 条）
        // ═══════════════════════════════════════════════════
        // CN
        r.add(Route.get("/api/quote/{code}", MarketQuoteHandlers.CnQuote.class));
        r.add(Route.get("/api/quotes/batch", MarketQuoteHandlers.CnBatchQuote.class));
        r.add(Route.get("/api/quote/{code}/kline", MarketQuoteHandlers.CnKLine.class));
        r.add(Route.get("/api/screen", MarketDataHandlers.Screen.class));
        r.add(Route.post("/api/data/collect", MarketDataHandlers.DataCollect.class));
        r.add(Route.get("/api/data/stats", MarketDataHandlers.DataStats.class));
        r.add(Route.get("/api/data/freshness", MarketDataHandlers.DataFreshness.class));
        r.add(Route.get("/api/sectors/trend", MarketDataHandlers.SectorTrend.class));
        r.add(Route.get("/api/sectors/acceleration", MarketDataHandlers.SectorAcceleration.class));
        // Alerts
        r.add(Route.get("/api/alerts", MarketHandlers.AlertsList.class));
        r.add(Route.post("/api/alerts", MarketHandlers.AlertsAdd.class));
        r.add(Route.delete("/api/alerts", MarketHandlers.AlertsRemove.class));
        // 站点配方（web_fetch 的 siteId）—— 用户配置，界面维护
        // 设置页：密钥录入（写 config.json，重启生效；响应只回掩码）
        r.add(Route.get("/api/settings/keys", SettingsHandlers.ListKeys.class));
        r.add(Route.put("/api/settings/keys", SettingsHandlers.SaveKeys.class));
        // 单机首启向导（local + loopback；cloud/非环回 handler 返回 404）
        r.add(Route.get("/api/setup/status", SetupHandlers.Status.class));
        r.add(Route.post("/api/setup/llm/test", SetupHandlers.LlmTest.class));

        r.add(Route.get("/api/sites", SiteHandlers.ListSites.class));
        r.add(Route.put("/api/sites/{id}", SiteHandlers.SaveSite.class));
        r.add(Route.delete("/api/sites/{id}", SiteHandlers.DeleteSite.class));
        r.add(Route.post("/api/sites/verify", SiteHandlers.VerifySite.class));
        // 长任务（run）：深挖提交后在这里查进度、取消
        r.add(Route.get("/api/runs/{id}", RunHandlers.GetRun.class));
        r.add(Route.post("/api/runs/{id}/cancel", RunHandlers.CancelRun.class));
        // LLM 历史重放的状态/结果/取消（提交端点依赖 LLM，见下方 addLlm）
        // 状态类端点用 runs/ 前缀：LLM 门控按路径模板匹配，不能和 POST {code} 同形。
        r.add(Route.get("/api/diagnosis-replay/runs/{runId}", AnalysisReplayHandlers.Status.class));
        r.add(Route.get("/api/diagnosis-replay/runs/{runId}/csv", AnalysisReplayHandlers.Csv.class));
        r.add(Route.post("/api/diagnosis-replay/runs/{runId}/cancel", AnalysisReplayHandlers.Cancel.class));
        // Watchlist
        r.add(Route.get("/api/watchlist/{market}", MarketHandlers.WatchlistGet.class));
        r.add(Route.post("/api/watchlist/{market}", MarketHandlers.WatchlistSave.class));
        // US
        r.add(Route.get("/api/us/quote/{ticker}", MarketQuoteHandlers.UsQuote.class));
        r.add(Route.get("/api/us/quotes/batch", MarketQuoteHandlers.UsBatchQuote.class));
        r.add(Route.get("/api/us/watchlist", MarketQuoteHandlers.UsWatchlist.class));
        r.add(Route.get("/api/us/kline/{ticker}", MarketQuoteHandlers.UsKLine.class));
        r.add(Route.get("/api/us/indicator/{ticker}/{name}", MarketQuoteHandlers.UsIndicator.class));
        // HK
        r.add(Route.get("/api/hk/quote/{code}", MarketQuoteHandlers.HkQuote.class));
        r.add(Route.get("/api/hk/quotes/batch", MarketQuoteHandlers.HkBatchQuote.class));
        r.add(Route.get("/api/hk/watchlist", MarketQuoteHandlers.HkWatchlist.class));
        r.add(Route.get("/api/hk/kline/{code}", MarketQuoteHandlers.HkKLine.class));
        r.add(Route.get("/api/hk/indicator/{code}/{name}", MarketQuoteHandlers.HkIndicator.class));
        // CN indicator
        r.add(Route.get("/api/cn/indicator/{code}/{name}", MarketQuoteHandlers.CnIndicator.class));
        // Data backfill + readiness
        r.add(Route.post("/api/data/backfill", MarketDataHandlers.BackfillStart.class));
        r.add(Route.get("/api/data/backfill/progress", MarketDataHandlers.BackfillStatus.class));
        r.add(Route.delete("/api/data/backfill", MarketDataHandlers.BackfillStop.class));
        r.add(Route.post("/api/data/periods/rebuild", MarketDataHandlers.PeriodRebuildStart.class));
        r.add(Route.get("/api/data/readiness", MarketDataHandlers.ReadinessStatus.class));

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
        // 数据源台账（只读快照：不调 healthCheck，不触发上游请求）
        r.add(Route.get("/api/data/sources", SystemHandlers.DataSources.class));
        // Sentiment / Pulse / Watchlist overview
        r.add(Route.get("/api/sentiment/{market}", AnalysisOpsHandlers.Sentiment.class));
        r.add(Route.get("/api/pulse/{code}", AnalysisOpsHandlers.Pulse.class));
        r.add(Route.get("/api/watchlist/overview/{market}", AnalysisOpsHandlers.WatchlistOverview.class));
        // Portfolio (read-only)
        r.add(Route.get("/api/portfolio", AnalysisOpsHandlers.PortfolioStateRoute.class));
        // Batch scoring / precompute / backtest orchestration
        r.add(Route.post("/api/batch/run", AnalysisBatchRunHandlers.BatchRun.class));
        r.add(Route.get("/api/batch/status", AnalysisBatchRunHandlers.BatchStatus.class));
        r.add(Route.delete("/api/batch", AnalysisBatchRunHandlers.BatchStop.class));
        r.add(Route.get("/api/batch/scores", AnalysisBatchScoresHandlers.BatchScores.class));
        r.add(Route.get("/api/selection/aigu", AnalysisBatchScoresHandlers.AiguSelection.class));
        r.add(Route.get("/api/batch/recommendations", AnalysisBatchScoresHandlers.BatchRecommendations.class));
        r.add(Route.get("/api/strategy/score/{code}", AnalysisBatchScoresHandlers.StrategyScore.class));
        r.add(Route.get("/api/strategy/health", SystemHandlers.StrategyHealth.class));
        r.add(Route.get("/api/precompute/readiness", AnalysisPrecomputeHandlers.PrecomputeReadiness.class));
        r.add(Route.get("/api/precompute/status", AnalysisPrecomputeHandlers.PrecomputeStatus.class));
        r.add(Route.get("/api/precompute/tech-status", AnalysisPrecomputeHandlers.PrecomputeTechStatus.class));
        r.add(Route.post("/api/precompute/factor", AnalysisPrecomputeHandlers.PrecomputeFactor.class));
        r.add(Route.post("/api/precompute/tech", AnalysisPrecomputeHandlers.PrecomputeTech.class));
        r.add(Route.post("/api/precompute/reset", AnalysisPrecomputeHandlers.PrecomputeReset.class));
        r.add(Route.post("/api/precompute/reset/tech", AnalysisPrecomputeHandlers.PrecomputeResetTech.class));
        r.add(Route.post("/api/backtest/run", AnalysisBacktestRunHandlers.BacktestRun.class));
        r.add(Route.post("/api/backtest/cancel", AnalysisBacktestRunHandlers.CancelBacktest.class));
        r.add(Route.get("/api/backtest/progress", AnalysisBacktestRunHandlers.BacktestProgress.class));
        r.add(Route.get("/api/backtest/results", AnalysisBacktestRunHandlers.BacktestResultsList.class));
        r.add(Route.get("/api/backtest/results/{runId}", AnalysisBacktestRunHandlers.BacktestResultGet.class));
        r.add(Route.get("/api/backtest/latest", AnalysisBacktestRunHandlers.BacktestLatest.class));

        // ═══════════════════════════════════════════════════
        // LLM 依赖端点 — 恒注册；未配置 LLM 时 LlmGateFilter 返回 503，
        // addLlm 断言每条路径都在 LlmGate 白名单（唯一清单来源）
        // ═══════════════════════════════════════════════════
        // DAG 定义回显不需要 LLM — 常驻（旧版误门控）
        r.add(Route.get("/api/dag", SystemHandlers.Dag.class));
        // Health
        addLlm(r,
            Route.get("/api/analysis/health", SystemHandlers.Health.class),
            // Diagnosis — CN
            Route.get("/api/analysis/{code}", AnalysisCnDiagnosisHandlers.Diagnose.class),
            Route.get("/api/analysis/{code}/stream", AnalysisCnDiagnosisHandlers.DiagnoseStream.class),
            Route.get("/api/analysis/{code}/trend", AnalysisCnDiagnosisHandlers.Trend.class),
            Route.get("/api/analysis/{code}/report", AnalysisCnDiagnosisHandlers.Report.class),
            Route.post("/api/analysis/{code}/rerun", AnalysisDiagnosisHandlers.ReRun.class),
            // Diagnosis — US / HK
            Route.get("/api/us/analysis/{ticker}", AnalysisMarketHandlers.UsDiagnose.class),
            Route.get("/api/us/analysis/{ticker}/stream", AnalysisMarketHandlers.UsDiagnoseStream.class),
            Route.get("/api/hk/analysis/{code}", AnalysisMarketHandlers.HkDiagnose.class),
            Route.get("/api/hk/analysis/{code}/stream", AnalysisMarketHandlers.HkDiagnoseStream.class),
            // Batch / Compare
            Route.get("/api/analysis/batch/{market}", AnalysisDiagnosisHandlers.BatchDiagnose.class),
            Route.get("/api/compare", AnalysisHistoryHandlers.Compare.class),
            // LLM 历史重放（异步长任务；与 quant 组合回测 /api/backtest/* 完全分开）
            Route.post("/api/diagnosis-replay/{code}", AnalysisReplayHandlers.SubmitOne.class),
            Route.post("/api/diagnosis-replay/batch/{market}", AnalysisReplayHandlers.SubmitBatch.class),
            // Portfolio execute + Memory reflect
            Route.post("/api/portfolio/execute", AnalysisOpsHandlers.PortfolioExecute.class),
            Route.post("/api/memory/{code}/reflect", AnalysisMemoryHandlers.MemoryReflect.class),
            // Chat —— 只有这两个真正调模型
            Route.post("/api/chat", ChatHandlers.SendMessage.class),
            // 提交即返回；进度走 /api/sessions/{id}/events
            Route.post("/api/chat/async", ChatHandlers.SendMessageAsync.class));

        // ═══════════════════════════════════════════════════
        // 画像 / 指标 / 事件流 / 调度（不依赖 LLM）
        // ═══════════════════════════════════════════════════
        r.add(Route.get("/api/profile", ProfileHandlers.GetProfile.class));
        r.add(Route.put("/api/profile", ProfileHandlers.PutProfile.class));
        // 画像引导的 3 条路由已删除（多轮状态机退场）：画像改由 agent 的 setup_profile 写入。
        // 保留 GET/PUT /api/profile 作为"直接读整条/整条覆盖"的低层接口。
        // Metrics
        r.add(Route.get("/api/metrics", MetricsHandler.class));
        // 会话级工具证据健康（过期证据/刷新告警，供监控面板）
        r.add(Route.get("/api/metrics/tool-freshness", MetricsToolFreshnessHandler.class));
        // LLM 用量与缓存命中（不依赖 LLM 配置 —— 没配时也应该返回"零请求"而不是 503）
        r.add(Route.get("/api/metrics/llm", MetricsLlmHandler.class));
        // 辩论收敛度（六个辩论节点是否在产生分歧）
        r.add(Route.get("/api/metrics/debate", MetricsDebateHandler.class));
        // 失效条件种类分布（决定后续建静态预警还是让 agent 定期复查）
        r.add(Route.get("/api/metrics/invalidation", MetricsInvalidationHandler.class));
        // 维护入口（幂等；把 cron 才能干的事变成可手动触发、可观察）
        r.add(Route.post("/api/maintenance/ledger-import",
            MaintenanceHandlers.LedgerImportRun.class));
        r.add(Route.post("/api/maintenance/ledger-backfill",
            MaintenanceHandlers.LedgerBackfillRun.class));
        // 内容索引修复记录（只读；修复由定时任务/运维触发）
        r.add(Route.get("/api/content-index/repairs", ContentIndexHandlers.Repairs.class));
        // 内容索引导出（JSONL；默认元数据，includeBody=true 内联正文）
        r.add(Route.get("/api/content-index/documents/export",
            ContentIndexExportHandlers.Documents.class));
        r.add(Route.get("/api/content-index/reports/export",
            ContentIndexExportHandlers.Reports.class));
        // 已存报告列表/详情（详情带来源卡片；与 /api/analysis/.../report 不同）
        r.add(Route.get("/api/reports", ReportHandlers.ListReports.class));
        r.add(Route.get("/api/reports/{id}", ReportHandlers.GetReport.class));
        // 决策账本的结论视图（回填只让数据可用，这里才把数据变成结论）
        r.add(Route.get("/api/ledger/stats", LedgerHandlers.Stats.class));
        r.add(Route.get("/api/ledger/roles", LedgerHandlers.RoleVerdicts.class));
        r.add(Route.get("/api/ledger/pending", LedgerHandlers.Pending.class));
        // 心法库（反省 → 规则；只能单向推进：candidate → verified → active → retired）
        r.add(Route.get("/api/playbook", PlaybookHandlers.ListEntries.class));
        r.add(Route.post("/api/playbook/generate", PlaybookHandlers.Generate.class));
        r.add(Route.post("/api/playbook/{id}/verify", PlaybookHandlers.Verify.class));
        r.add(Route.post("/api/playbook/{id}/activate", PlaybookHandlers.Activate.class));
        r.add(Route.post("/api/playbook/{id}/retire", PlaybookHandlers.Retire.class));
        // SSE event stream
        r.add(Route.get("/api/events/stream", SystemHandlers.SseStream.class));
        // 会话与能力清单 —— **不依赖 LLM**：读事件流、读能力目录、发控制信号都不调模型。
        // 放进 addLlm 会让"未配 key 时连历史都看不到"，也让启动断言失真。
        r.add(Route.get("/api/sessions", SessionLifecycleHandlers.ListSessions.class));
        // 一个 PM 的履历：身份（风格人设）+ 判断史（decision_ledger 的时间线视角）
        r.add(Route.get("/api/pm/{style}", PmHandlers.Dossier.class));
        r.add(Route.get("/api/sessions/{id}/events", SessionLifecycleHandlers.Events.class));
        r.add(Route.get("/api/sessions/{id}/status", SessionLifecycleHandlers.Status.class));
        r.add(Route.post("/api/sessions/{id}/rewind", SessionLifecycleHandlers.Rewind.class));
        r.add(Route.get("/api/watch", WatchHandlers.Status.class));
        r.add(Route.post("/api/sessions/{id}/interrupt", SessionQueueHandlers.Interrupt.class));
        r.add(Route.post("/api/sessions/{id}/continue", SessionQueueHandlers.ContinueQueue.class));
        // 运行中补充一句（下一次模型调用前生效；不接受则转排队）
        r.add(Route.post("/api/sessions/{id}/steer", SessionQueueHandlers.Steer.class));
        r.add(Route.post("/api/sessions/{id}/approvals", SessionApprovalHandlers.Approvals.class));
        r.add(Route.get("/api/sessions/{id}/approvals/pending",
            SessionApprovalHandlers.PendingApprovalList.class));
        r.add(Route.post("/api/sessions/{id}/approvals/{approvalId}/decide",
            SessionApprovalHandlers.DecideApproval.class));
        // 独立于 turn 的用户问题：列表 / 回答 / 撤回
        r.add(Route.get("/api/sessions/{id}/questions", SessionQuestionHandlers.ListQuestions.class));
        r.add(Route.post("/api/sessions/{id}/questions/{questionId}/answer",
            SessionQuestionHandlers.AnswerQuestion.class));
        r.add(Route.post("/api/sessions/{id}/questions/{questionId}/withdraw",
            SessionQuestionHandlers.WithdrawQuestion.class));
        r.add(Route.get("/api/chat/history", ChatHandlers.GetHistory.class));
        r.add(Route.delete("/api/chat/session", ChatHandlers.ClearSession.class));
        r.add(Route.post("/api/chat/session/restore", ChatHandlers.RestoreSession.class));
        r.add(Route.delete("/api/chat/session/permanent",
            ChatHandlers.PermanentDeleteSession.class));
        r.add(Route.get("/api/abilities", AbilityHandlers.ListAbilities.class));
        r.add(Route.get("/api/abilities/{id}/tools", AbilityHandlers.AbilityTools.class));
        r.add(Route.get("/api/roles", RoleHandlers.ListRoles.class));
        // 产品命令目录与执行入口：Web/TUI/Agent Tool 共用同一 CommandBus
        r.add(Route.get("/api/commands", CommandHandlers.ListCommands.class));
        r.add(Route.post("/api/commands/{id}", CommandHandlers.RunCommand.class));
        r.add(Route.get("/api/commands/audit", CommandHandlers.Audit.class));

        // Scheduler（不依赖 LLM — ScheduleManager 常驻绑定）
        r.add(Route.get("/api/scheduler", SystemHandlers.SchedulerStatus.class));
        r.add(Route.post("/api/scheduler/{id}/run", SystemHandlers.SchedulerRun.class));
        r.add(Route.get("/api/metrics/channels", com.jujin.agent.web.handler.MetricsChannelsHandler.class));
        r.add(Route.get("/api/schedules", SystemHandlers.SchedulesHandler.class));
        r.add(Route.post("/api/schedules", SystemHandlers.SchedulesHandler.class));
        r.add(Route.post("/api/schedules/{id}/resume", SystemHandlers.SchedulesHandler.class));
        r.add(Route.post("/api/schedules/{id}/pause", SystemHandlers.PauseSchedule.class));
        r.add(Route.post("/api/schedules/{id}/run", SystemHandlers.RunSchedule.class));
        r.add(Route.delete("/api/schedules/{id}", SystemHandlers.SchedulesHandler.class));
        r.add(Route.get("/api/schedules/{id}/runs", SystemHandlers.ScheduleRunsHandler.class));
        r.add(Route.get("/api/scheduler/status", SystemHandlers.TaskProgressStatus.class));
        r.add(Route.get("/api/scheduler/{id}/status", SystemHandlers.TaskProgressStatus.class));

        // ── 门控清单安装（启动钩子，此时路由表已完整）──
        // 传全部已注册路径：LlmGate 据此把"精确命中静态端点"优先于"模板匹配"，
        // 从而不再需要手写 8 条例外（/api/analysis/history 会被 {code} 模板吞掉）。
        b.contribute(com.jujin.freeway.ioc.RuntimeHook.class).add(
            "web.llm-gate",
            new com.jujin.freeway.ioc.RuntimeHook() {
                @Override public void start(com.jujin.freeway.ioc.Container c) {
                    var all = c.extension(Route.class).all().stream().map(Route::path).toList();
                    LlmGate.install(llmPaths, all);
                }
            });
    }

    /**
     * LLM 依赖路由注册 —— **注册即打标**，白名单由这里自动生成。
     *
     * <p>旧实现在这里断言"路径必须已列入 LlmGate 白名单"，于是新增一个 LLM 端点
     * 要改两处（路由 + 清单），漏改就在线上表现为"没配 key 时 500 而非 503+指引"。
     * 现在清单反过来从注册派生，断言失去意义，一并删掉。
     */
    private void addLlm(Contribution<Route> r, Route... routes) {
        for (Route rt : routes) {
            llmPaths.add(rt.path());
            r.add(rt);
        }
    }
}
