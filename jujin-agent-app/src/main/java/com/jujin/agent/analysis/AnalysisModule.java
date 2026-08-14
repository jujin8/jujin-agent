package com.jujin.agent.analysis;

import com.jujin.agent.analyst.*;
import com.jujin.agent.analyst.analyst.*;
import com.jujin.agent.analyst.debate.*;
import com.jujin.agent.analyst.manager.ResearchManager;
import com.jujin.agent.analysis.handler.*;
import com.jujin.agent.data.*;
import com.jujin.agent.strategy.*;
import com.jujin.agent.backtest.*;
import com.jujin.agent.data.store.LocalDataStore;
import com.jujin.agent.app.ConfigBootstrap;
import com.jujin.agent.scheduler.ScheduleManager;
import com.jujin.freeway.flow.FlowDriver;
import com.jujin.freeway.flow.FlowDriverDefault;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class AnalysisModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisModule.class);
    private volatile ScheduleManager schedulerRef;


    @Override
    public void bind(Binder b) {
        // Check API key via app config provider (sysprop → env → config.json, with DEEPSEEK fallback)
        boolean ready = ConfigBootstrap.resolveApiKey() != null;

        // ── IoC bindings (always available, no LLM dependency) ─
        b.bind(DiagnosisMemory.class).to(DiagnosisMemory.class);
        b.bind(DiagnosisStoreV2.class).to(DiagnosisStoreV2.class);
        b.bind(InvestStyleProfile.class).to(InvestStyleProfile.defaultProfile());
        b.bind(DiagnosisFreshness.class).to(DiagnosisFreshness.class);
        b.bind(BatchDiagnosisService.class).to(BatchDiagnosisService.class);
        b.bind(BatchScoreEngine.class).to(BatchScoreEngine.class);
        b.bind(FactorEngine.class).to(FactorEngine.class);
        b.bind(RecommendationService.class).to(RecommendationService.class);
        b.bind(SectorHeatService.class).to(SectorHeatService.class);
        b.bind(BacktestEngine.class).to(BacktestEngine.class);
        b.bind(BacktestSerializer.class).to(BacktestSerializer.class);
        b.bind(com.jujin.agent.strategy.FactorPrecomputeService.class)
            .to(com.jujin.agent.strategy.FactorPrecomputeService.class);
        b.bind(com.jujin.agent.strategy.TechPrecomputeService.class)
            .to(com.jujin.agent.strategy.TechPrecomputeService.class);
        b.bind(com.jujin.agent.backtest.KlineMarketDataAccess.class).to(
            com.jujin.agent.backtest.KlineMarketDataAccess.class);
        b.bind(com.jujin.agent.backtest.ScoringSignalProviderFactory.class)
            .to(com.jujin.agent.backtest.ScoringSignalProviderFactory.class);
        b.bind(com.jujin.agent.backtest.KlineMarketDataAccessFactory.class)
            .to(com.jujin.agent.backtest.KlineMarketDataAccessFactory.class);
        b.bind(PortfolioService.class).to(PortfolioService.class);
        b.bind(LocalDataStore.class).to(LocalDataStore.class);

        // Override default FlowDriver with virtual-thread executor for parallel DAG nodes
        b.contribute(FlowDriver.class).add("default",
            new FlowDriverDefault(null, Executors.newVirtualThreadPerTaskExecutor()));

        // ═══════════════════════════════════════════════════════
        // Routes — always available (no LLM dependency)
        // ═══════════════════════════════════════════════════════

        var routes = b.contribute(Route.class);

        // Search
        routes.add(Route.get("/api/search", AnalysisSystemHandlers.Search.class));

        // Memory API (list, get, delete — reflect needs AnalyseGraph)
        routes.add(Route.get("/api/memory", AnalysisMemoryHandlers.MemoryList.class));
        routes.add(Route.get("/api/memory/{code}", AnalysisMemoryHandlers.MemoryGet.class));
        routes.add(Route.delete("/api/memory/{code}", AnalysisMemoryHandlers.MemoryDelete.class));

        // History (V2 — not LLM-dependent)
        routes.add(Route.get("/api/analysis/{code}/history", AnalysisCnDiagnosisHandlers.GetDiagnosisHistory.class));
        routes.add(Route.get("/api/analysis/history", AnalysisHistoryHandlers.HistoryRange.class));

        // System (stats, latest, full health)
        routes.add(Route.get("/api/analysis/stats", AnalysisSystemHandlers.Stats.class));
        routes.add(Route.get("/api/analysis/latest", AnalysisSystemHandlers.Latest.class));
        routes.add(Route.get("/api/health/all", AnalysisSystemHandlers.FullHealth.class));

        // Sentiment / Pulse / Watchlist overview
        routes.add(Route.get("/api/sentiment/{market}", AnalysisOpsHandlers.Sentiment.class));
        routes.add(Route.get("/api/pulse/{code}", AnalysisOpsHandlers.Pulse.class));
        routes.add(Route.get("/api/watchlist/overview/{market}", AnalysisOpsHandlers.WatchlistOverview.class));

        // Portfolio (read-only state)
        routes.add(Route.get("/api/portfolio", AnalysisOpsHandlers.PortfolioStateRoute.class));

        // Batch scoring (no LLM required)
        routes.add(Route.post("/api/batch/run", AnalysisBatchHandlers.BatchRun.class));
        routes.add(Route.get("/api/batch/status", AnalysisBatchHandlers.BatchStatus.class));
        routes.add(Route.get("/api/batch/scores", AnalysisBatchHandlers.BatchScores.class));
        routes.add(Route.delete("/api/batch", AnalysisBatchHandlers.BatchStop.class));
        routes.add(Route.get("/api/batch/recommendations", AnalysisBatchHandlers.BatchRecommendations.class));
        routes.add(Route.get("/api/strategy/score/{code}", AnalysisBatchHandlers.StrategyScore.class));
        routes.add(Route.get("/api/precompute/readiness", AnalysisBatchHandlers.PrecomputeReadiness.class));
        routes.add(Route.get("/api/precompute/status", AnalysisBatchHandlers.PrecomputeStatus.class));
        routes.add(Route.get("/api/precompute/tech-status", AnalysisBatchHandlers.PrecomputeTechStatus.class));
        routes.add(Route.post("/api/precompute/factor", AnalysisBatchHandlers.PrecomputeFactor.class));
        routes.add(Route.post("/api/precompute/tech", AnalysisBatchHandlers.PrecomputeTech.class));
        routes.add(Route.post("/api/precompute/reset", AnalysisBatchHandlers.PrecomputeReset.class));
        routes.add(Route.post("/api/precompute/reset/tech", AnalysisBatchHandlers.PrecomputeResetTech.class));
        routes.add(Route.post("/api/backtest/run", AnalysisBatchHandlers.BacktestRun.class));
        routes.add(Route.get("/api/backtest/progress", AnalysisBatchHandlers.BacktestProgress.class));
        routes.add(Route.get("/api/backtest/results", AnalysisBatchHandlers.BacktestResultsList.class));
        routes.add(Route.get("/api/backtest/results/{runId}", AnalysisBatchHandlers.BacktestResultGet.class));
        routes.add(Route.get("/api/backtest/latest", AnalysisBatchHandlers.BacktestLatest.class));

        if (!ready) {
            var help = Map.of("error", "LLM not configured",
                "help", "Set env: LLM_API_KEY, LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL");
            // LLM-dependent endpoints — return 503 with help message
            for (var p : List.of(
                    "/api/chat",
                    "/api/analysis/health",
                    "/api/analysis/{code}", "/api/analysis/{code}/stream",
                    "/api/analysis/{code}/trend", "/api/analysis/{code}/report",
                    "/api/us/analysis/{ticker}", "/api/us/analysis/{ticker}/stream",
                    "/api/hk/analysis/{code}", "/api/hk/analysis/{code}/stream",
                    "/api/compare", "/api/datafeed",
                    "/api/backtest/{code}", "/api/backtest/batch/{market}",
                    "/api/backtest/batch/{market}/csv"))
                routes.add(Route.get(p, ctx -> ctx.sendJson(503, help)));
            for (var p : List.of(
                    "/api/analysis/{code}/rerun",
                    "/api/analysis/batch/{market}",
                    "/api/memory/{code}/reflect",
                    "/api/portfolio/execute"))
                routes.add(Route.post(p, ctx -> ctx.sendJson(503, help)));
            // DAG needs AnalyseGraph — also return 503
            routes.add(Route.get("/api/dag", ctx -> ctx.sendJson(503, help)));
            return;
        }

        // ═══════════════════════════════════════════════════════
        // LLM-dependent IoC bindings
        // ═══════════════════════════════════════════════════════

        // Diagnosis pipeline sub-components (field-injected into AnalyseGraph)
        b.bind(AnalystMarket.class).to(AnalystMarket.class);
        b.bind(AnalystFundamentals.class).to(AnalystFundamentals.class);
        b.bind(AnalystSentiment.class).to(AnalystSentiment.class);
        b.bind(AnalystNews.class).to(AnalystNews.class);
        b.bind(AnalystPolicy.class).to(AnalystPolicy.class);
        b.bind(AnalystLockup.class).to(AnalystLockup.class);
        b.bind(AnalystHotMoney.class).to(AnalystHotMoney.class);
        b.bind(ResearchManager.class).to(ResearchManager.class);
        b.bind(DebateBullBear.class).to(DebateBullBear.class);
        b.bind(DebateRisk.class).to(DebateRisk.class);
        b.bind(DebateNeutral.class).to(DebateNeutral.class);
        b.bind(Observer.class).to(Observer.class);
        b.bind(AssumptionExtractor.class).to(AssumptionExtractor.class);
        b.bind(CatalystHunter.class).to(CatalystHunter.class);
        b.bind(CompletenessGate.class).to(CompletenessGate.class);

        b.bind(DiagnosisEngine.class).to(AnalyseGraph.class);
        b.bind(com.jujin.agent.analyst.PlanMaker.class)
            .to(com.jujin.agent.analyst.PlanMaker.class);
        b.bind(com.jujin.agent.analyst.TradePlanner.class)
            .to(com.jujin.agent.analyst.TradePlanner.class);
        b.bind(com.jujin.agent.analyst.PmDecider.class)
            .to(com.jujin.agent.analyst.PmDecider.class);
        b.bind(com.jujin.agent.analyst.DataAssembler.class)
            .to(com.jujin.agent.analyst.DataAssembler.class);
        b.bind(com.jujin.agent.analyst.QualityGuard.class)
            .to(com.jujin.agent.analyst.QualityGuard.class);
        b.bind(com.jujin.agent.analyst.ReflectionEngine.class)
            .to(com.jujin.agent.analyst.ReflectionEngine.class);
        b.bind(com.jujin.agent.analyst.GraphSetup.class)
            .to(com.jujin.agent.analyst.GraphSetup.class);
        b.bind(SearchRouter.class).to(SearchRouter.class);
        b.bind(DiagnosisReplayService.class).to(DiagnosisReplayService.class);
        // LLM client bindings (fast / deep / thinking)
        b.bind(LlmClient.class).id("fast").to(LlmClientDefault.FastLlmClient.class).primary();
        b.bind(LlmClient.class).id("deep").to(LlmClientDefault.DeepLlmClient.class);
        b.bind(LlmClient.class).id("thinking").to(LlmClientDefault.ThinkingLlmClient.class);

        // ═══════════════════════════════════════════════════════
        // LLM-dependent routes
        // ═══════════════════════════════════════════════════════

        var r = b.contribute(Route.class);

        // DAG (needs AnalyseGraph — registered here when LLM is ready)
        r.add(Route.get("/api/dag", AnalysisSystemHandlers.Dag.class));

        // Health
        r.add(Route.get("/api/analysis/health", AnalysisSystemHandlers.Health.class));

        // Diagnosis — CN
        r.add(Route.get("/api/analysis/{code}", AnalysisCnDiagnosisHandlers.Diagnose.class));
        r.add(Route.get("/api/analysis/{code}/stream", AnalysisCnDiagnosisHandlers.DiagnoseStream.class));
        r.add(Route.get("/api/analysis/{code}/latest", AnalysisCnDiagnosisHandlers.GetLatestDiagnosis.class));
        r.add(Route.post("/api/analysis/batch/status", AnalysisCnDiagnosisHandlers.BatchDiagnosisStatus.class));
        r.add(Route.get("/api/analysis/{code}/trend", AnalysisCnDiagnosisHandlers.Trend.class));
        r.add(Route.get("/api/analysis/{code}/report", AnalysisCnDiagnosisHandlers.Report.class));
        r.add(Route.post("/api/analysis/{code}/rerun", AnalysisDiagnosisHandlers.ReRun.class));

        // Diagnosis — US
        r.add(Route.get("/api/us/analysis/{ticker}", AnalysisMarketHandlers.UsDiagnose.class));
        r.add(Route.get("/api/us/analysis/{ticker}/stream", AnalysisMarketHandlers.UsDiagnoseStream.class));

        // Diagnosis — HK
        r.add(Route.get("/api/hk/analysis/{code}", AnalysisMarketHandlers.HkDiagnose.class));
        r.add(Route.get("/api/hk/analysis/{code}/stream", AnalysisMarketHandlers.HkDiagnoseStream.class));

        // Batch / Compare
        r.add(Route.get("/api/analysis/batch/{market}", AnalysisDiagnosisHandlers.BatchDiagnose.class));
        r.add(Route.get("/api/compare", AnalysisHistoryHandlers.Compare.class));

        // Backtest
        r.add(Route.get("/api/backtest/{code}", AnalysisBacktestHandlers.Backtest.class));
        r.add(Route.get("/api/backtest/batch/{market}", AnalysisBacktestHandlers.BatchBacktest.class));
        r.add(Route.get("/api/backtest/batch/{market}/csv", AnalysisBacktestHandlers.BatchBacktestCsv.class));

        // Portfolio execute (trade execution needs AnalyseGraph)
        r.add(Route.post("/api/portfolio/execute", AnalysisOpsHandlers.PortfolioExecute.class));

        // Memory reflect (needs AnalyseGraph)
        r.add(Route.post("/api/memory/{code}/reflect", AnalysisMemoryHandlers.MemoryReflect.class));

        // DataFeed info
        r.add(Route.get("/api/datafeed", AnalysisSystemHandlers.DataFeedInfo.class));

        // Scheduler status
        r.add(Route.get("/api/scheduler", ctx -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("running", schedulerRef != null && schedulerRef.isRunning());
            m.put("tasks", schedulerRef != null ? schedulerRef.status() : List.of());
            ctx.sendJson(200, m);
        }));

        // Scheduler manual trigger
        r.add(Route.post("/api/scheduler/{id}/run", ctx -> {
            if (schedulerRef == null) {
                ctx.sendJson(503, Map.of("error", "scheduler not started"));
                return;
            }
            String id = DataUtils.pathVar(ctx, "id");
            var result = schedulerRef.runNow(id);
            ctx.sendJson(result.containsKey("error") && !result.containsKey("status") ? 400 : 200, result);
        }));

        // ── LLM health check (aggregated at /health) ────────
        b.bind(com.jujin.freeway.http.filter.HealthCheck.class).to(new AnalysisHealthCheck(ready)).primary();

        // ═══════════════════════════════════════════════════════
        // Runtime Hooks
        // ═══════════════════════════════════════════════════════

        b.bind(ScheduleManager.class).to(ScheduleManager.class);

        // ── Central ScheduleManager — replaces auto.diag + auto.reflect ──
        // Default schedule (overridable via config/agent.scheduler.* env/sysprop):
        //   collect   30 15 * * 1-5  K-line + sector + alerts
        //   batch     0  17 * * 1-5  quantitative scoring + recommendations
        //   reflect   0  6  * * 1-5  resolve pending memory entries
        //   cleanup   0  3  * * *    purge old checkpoints + stale data
        //   backtest  0  4  * * 1    run strategy backtest
        b.contribute(RuntimeHook.class).add("agent.scheduler", new RuntimeHook() {

            @Override
            public void start(Container c) {
                var mgr = c.get(ScheduleManager.class);
                schedulerRef = mgr;

                // ── collect: full market stale-only K-line + sector + alerts ──
                mgr.register("collect", cfg("agent.scheduler.collect", "30 15 * * 1-5"), () -> {
                    try {
                        int n = c.get(com.jujin.agent.data.db.DataCollector.class).collectAllIfStale(1);
                        LOG.info("[collect] full market stale: {} bars", n);
                    } catch (Exception e) {
                        LOG.warn("[collect] K-line failed: {}", e.getMessage());
                    }
                    try {
                        int s = c.get(com.jujin.agent.data.db.SectorCollector.class).collectAll();
                        LOG.info("Auto-collected {} sector entries", s);
                    } catch (Exception e) {
                        LOG.warn("[collect] sector failed: {}", e.getMessage());
                    }
                    try {
                        var triggered = c.get(com.jujin.agent.data.AlertService.class)
                            .check(c.get(com.jujin.agent.data.TencentQuoteClient.class));
                        for (var a : triggered) {
                            c.get(com.jujin.freeway.ioc.EventBus.class).publish(
                                new com.jujin.agent.data.AgentEvent.PriceAlert(
                                    a.code(), a.name(), a.direction(), a.targetPrice(),
                                    "预警: " + a.name() + "(" + a.code() + ") " + a.direction() + " " + a.targetPrice()));
                            c.get(com.jujin.agent.data.WebhookClient.class)
                                .send("价格预警: " + a.name() + "(" + a.code() + ") " + a.direction() + " " + a.targetPrice());
                        }
                    } catch (Exception e) {
                        LOG.warn("[collect] alerts check failed: {}", e.getMessage());
                        if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                    }
                    // ── 增量预计算：L1 数据采集 → L2 预计算 ──
                    // 15:30 K 线采集完成后，K 线文件已更新到最新交易日。
                    // 此时调 sync() 对比 L1/L2 日期边界，有缺口则触发 precomputeIncremental。
                    // 若 L2 为空（首次初始化），sync() 会跳过并提示手动跑 fa precompute。
                    // 此步完成后的 L2 数据供 17:00 batch 评分使用。
                    try {
                        var syncResult = c.get(com.jujin.agent.strategy.FactorPrecomputeService.class).sync();
                        if (syncResult.synced()) {
                            LOG.info("[collect] precompute synced: {} → {}",
                                syncResult.from(), syncResult.to());
                        } else {
                            LOG.debug("[collect] precompute sync skipped: {}", syncResult.message());
                        }
                    } catch (Exception e) {
                        LOG.warn("[collect] precompute sync failed: {}", e.getMessage());
                        if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                    }
                });

                // ── batch: full quantitative scoring + recommendations ──
                mgr.register("batch", cfg("agent.scheduler.batch", "0 17 * * 1-5"), () -> {
                    if (BacktestEngine.hasActive()) {
                        LOG.info("[batch] skipped — backtest in progress");
                        return;
                    }
                    var bds = c.get(BatchDiagnosisService.class);
                    if (!bds.isRunning()) {
                        var result = bds.run();
                        LOG.info("[batch] scoring done: {} stocks", result.totalScored());
                    }
                });

                // ── reflect: resolve pending memory entries ──
                mgr.register("reflect", cfg("agent.scheduler.reflect", "0 6 * * 1-5"), () -> {
                    try {
                        c.get(DiagnosisEngine.class).resolveAllPending();
                        LOG.info("[reflect] resolved all pending entries");
                    } catch (Exception e) {
                        LOG.warn("[reflect] failed: {}", e.getMessage());
                    }
                });

                // ── cleanup: purge old checkpoints + stale outputs ──
                // 修复：注释声明"cleanup 0 3 * * *"但从未注册 → 检查点/批量输出/节点缓存
                // 无限累积。TTL：checkpoint 1 天；batch 输出 / 回测快照 / 节点缓存 14 天。
                mgr.register("cleanup", cfg("agent.scheduler.cleanup", "0 3 * * *"), () -> {
                    try {
                        int purged = 0;
                        var root = com.jujin.agent.data.StoragePaths.ROOT;
                        purged += purgeOlderThan(root.resolve(com.jujin.agent.data.StoragePaths.RUNTIME_CHECKPOINT),
                            java.time.Duration.ofDays(1), "checkpoint");
                        purged += purgeOlderThan(root.resolve(com.jujin.agent.data.StoragePaths.OUTPUTS_BATCH),
                            java.time.Duration.ofDays(14), "batch-output");
                        purged += purgeOlderThan(root.resolve(com.jujin.agent.data.StoragePaths.OUTPUTS_BACKTEST),
                            java.time.Duration.ofDays(14), "backtest-snapshot");
                        purged += purgeOlderThan(root.resolve(com.jujin.agent.data.StoragePaths.STORE_DIAGNOSIS_NODE_CACHE),
                            java.time.Duration.ofDays(14), "node-cache");
                        LOG.info("[cleanup] purged {} stale files", purged);
                    } catch (Exception e) {
                        LOG.warn("[cleanup] failed: {}", e.getMessage());
                    }
                });

                mgr.start();
            }

            @Override
            public void stop(Container c) {
                if (schedulerRef != null) { schedulerRef.stop(); schedulerRef = null; }
            }
        }).after("data.warmup");
    }

    /** Resolve a scheduler cron config from sysprop/env/FREEWAY_ prefix. */
    private static String cfg(String key, String def) {
        // Try exact match, then FREEWAY_ prefix, then return default
        var v = ConfigBootstrap.resolve(key);
        return v != null ? v : def;
    }

    /**
     * 递归删除目录下超过 TTL 的文件（保留目录本身与子目录结构）。
     * 供 cleanup 任务使用；仅删文件，不碰目录，避免误删仍被引用的路径。
     */
    private static int purgeOlderThan(java.nio.file.Path dir, java.time.Duration ttl, String tag) {
        if (!java.nio.file.Files.isDirectory(dir)) return 0;
        long cutoff = System.currentTimeMillis() - ttl.toMillis();
        int purged = 0;
        try (var stream = java.nio.file.Files.walk(dir)) {
            for (var p : stream.filter(java.nio.file.Files::isRegularFile).toList()) {
                try {
                    if (p.toFile().lastModified() < cutoff) {
                        java.nio.file.Files.deleteIfExists(p);
                        purged++;
                    }
                } catch (Exception e) {
                    LOG.debug("[cleanup:{}] skip {}: {}", tag, p, e.getMessage());
                }
            }
        } catch (Exception e) {
            LOG.warn("[cleanup] scan {} failed: {}", dir, e.getMessage());
        }
        return purged;
    }

    /** Health check — LLM readiness + market coverage. Replaces former lambda binding. */
    public static final class AnalysisHealthCheck implements com.jujin.freeway.http.filter.HealthCheck {
        private final boolean ready;
        public AnalysisHealthCheck(boolean ready) { this.ready = ready; }
        @Override public Map<String, Object> check() {
            var m = new LinkedHashMap<String, Object>();
            m.put("ready", ready);
            m.put("markets", "CN,US,HK");
            return m;
        }
    }

}
