package com.jujin.agent.analysis;

import com.jujin.agent.analyst.*;
import com.jujin.agent.analyst.analyst.*;
import com.jujin.agent.analyst.debate.*;
import com.jujin.agent.analyst.manager.ResearchManager;
import com.jujin.agent.quant.*;
import com.jujin.agent.quant.backtest.*;
import com.jujin.agent.data.store.LocalDataStore;
import com.jujin.agent.app.ConfigBootstrap;
import com.jujin.agent.scheduler.ScheduleManager;
import com.jujin.freeway.flow.FlowDriver;

import java.time.LocalDate;
import com.jujin.freeway.flow.FlowDriverDefault;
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

    @Override
    public void bind(Binder b) {
        // Check API key via app config provider (sysprop → env → config.json, with DEEPSEEK fallback)
        boolean ready = ConfigBootstrap.resolveApiKey() != null;

        // ── IoC bindings (always available, no LLM dependency) ─
        b.bind(DiagnosisMemory.class).to(DiagnosisMemory.class);
        b.bind(DiagnosisStoreV2.class).to(DiagnosisStoreV2.class);
        b.bind(AiguQuantFactorSource.class).to(QuantAiguFactorSource.class);
        b.bind(InvestStyleProfile.class).to(
            InvestStyleProfile.of(ConfigBootstrap.resolve("AGENT_INVEST_STYLE") != null
                ? ConfigBootstrap.resolve("AGENT_INVEST_STYLE") : "value"));
        b.bind(DiagnosisFreshness.class).to(DiagnosisFreshness.class);
        b.bind(BatchScoringService.class).to(BatchScoringService.class);
        b.bind(BatchScoreEngine.class).to(BatchScoreEngine.class);
        b.bind(FactorEngine.class).to(FactorEngine.class);
        b.bind(RecommendationService.class).to(RecommendationService.class);
        b.bind(SectorHeatService.class).to(SectorHeatService.class);
        b.bind(BacktestEngine.class).to(BacktestEngine.class);
        b.bind(BacktestSerializer.class).to(BacktestSerializer.class);
        b.bind(com.jujin.agent.quant.FactorPrecomputeService.class)
            .to(com.jujin.agent.quant.FactorPrecomputeService.class);
        b.bind(com.jujin.agent.quant.TechPrecomputeService.class)
            .to(com.jujin.agent.quant.TechPrecomputeService.class);
        b.bind(com.jujin.agent.quant.backtest.KlineMarketDataAccess.class).to(
            com.jujin.agent.quant.backtest.KlineMarketDataAccess.class);
        b.bind(com.jujin.agent.quant.backtest.ScoringSignalProviderFactory.class)
            .to(com.jujin.agent.quant.backtest.ScoringSignalProviderFactory.class);
        b.bind(com.jujin.agent.quant.backtest.KlineMarketDataAccessFactory.class)
            .to(com.jujin.agent.quant.backtest.KlineMarketDataAccessFactory.class);
        b.bind(PortfolioService.class).to(PortfolioService.class);
        b.bind(LocalDataStore.class).to(LocalDataStore.class);
        b.bind(StrategyHealthService.class).to(StrategyHealthService.class);

        // ── 策略插件注册 ──
        // 内置四策略（momentum/value/garp/aigu）。移除策略 = 删除对应一行：
        // 回测/多策略/批量评分自动跟随（Extension 驱动），评分展示协议不变。
        var strategyContribution = b.contribute(com.jujin.agent.quant.strategy.StrategyPlugin.class);
        strategyContribution.add(com.jujin.agent.quant.strategy.MomentumPlugin.class);
        strategyContribution.add(com.jujin.agent.quant.strategy.ValuePlugin.class);
        strategyContribution.add(com.jujin.agent.quant.strategy.GarpPlugin.class);
        strategyContribution.add(com.jujin.agent.quant.strategy.AiguPlugin.class);

        // Override default FlowDriver with virtual-thread executor for parallel DAG nodes
        b.contribute(FlowDriver.class).add("default",
            new FlowDriverDefault(null, Executors.newVirtualThreadPerTaskExecutor()));

        // ScheduleManager 常驻绑定（调度器不依赖 LLM；路由在 web/HttpModule 常驻注册）
        b.bind(ScheduleManager.class).to(ScheduleManager.class);

        if (ready) {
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
        // ── LLM health check (aggregated at /health) ────────
        b.bind(com.jujin.freeway.http.filter.HealthCheck.class).to(new AnalysisHealthCheck(ready)).primary();

        // ═══════════════════════════════════════════════════════
        }

        // Runtime Hooks
        // ═══════════════════════════════════════════════════════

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

                // ── collect: full market stale-only K-line + sector + alerts ──
                mgr.register("collect", cfg("agent.scheduler.collect", "30 15 * * 1-5"), () -> {
                    // ── 市场上下文指数（REL_MOMENTUM/bullRelax 基准，须先于因子预计算）──
                    try {
                        int idx = c.get(com.jujin.agent.data.db.DataCollector.class).collectIndexes();
                        LOG.info("[collect] market indexes: {}", idx);
                    } catch (Exception e) {
                        LOG.warn("[collect] index failed: {}", e.getMessage());
                    }
                    try {
                        int n = c.get(com.jujin.agent.data.db.DataCollector.class).collectAllIfStale(1);
                        LOG.info("[collect] full market stale: {} bars", n);
                    } catch (Exception e) {
                        LOG.warn("[collect] K-line failed: {}", e.getMessage());
                    }
                    try {
                        // 复权基准失效检测：前复权数据除权后整体过期，定向重采失效股
                        int d = c.get(com.jujin.agent.data.db.DataCollector.class).collectDrifted();
                        LOG.info("[collect] drifted recollect: {} bars", d);
                    } catch (Exception e) {
                        LOG.warn("[collect] drifted recollect failed: {}", e.getMessage());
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
                        var syncResult = c.get(com.jujin.agent.quant.FactorPrecomputeService.class).sync();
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

                // ── weekly-collect: 定期全量重采（兜底 drift 检测漏报的小比例分红/跳空<板上限）──
                mgr.register("weekly-collect", cfg("agent.scheduler.weekly-collect", "0 14 * * 6"), () -> {
                    try {
                        int n = c.get(com.jujin.agent.data.db.DataCollector.class).collectAll();
                        LOG.info("[weekly-collect] full market recollect: {} bars", n);
                        int d = c.get(com.jujin.agent.data.db.DataCollector.class).collectDrifted();
                        LOG.info("[weekly-collect] drifted recollect: {} bars", d);
                    } catch (Exception e) {
                        LOG.warn("[weekly-collect] K-line failed: {}", e.getMessage());
                    }
                    try {
                        var pre = c.get(com.jujin.agent.quant.FactorPrecomputeService.class);
                        pre.precomputeAll(LocalDate.now().minusDays(120), LocalDate.now());
                        LOG.info("[weekly-collect] precompute all done");
                    } catch (Exception e) {
                        LOG.warn("[weekly-collect] precompute failed: {}", e.getMessage());
                    }
                });

                // ── batch: full quantitative scoring + recommendations ──
                mgr.register("batch", cfg("agent.scheduler.batch", "0 17 * * 1-5"), () -> {
                    if (BacktestEngine.hasActive()) {
                        LOG.info("[batch] skipped — backtest in progress");
                        return;
                    }
                    var bds = c.get(BatchScoringService.class);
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
                // 无限累积。TTL：checkpoint 1 天；batch 输出 / 回测快照 / 节点缓存 /
                // 分析师会话缓存 14 天。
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
                        purged += purgeOlderThan(root.resolve(com.jujin.agent.data.StoragePaths.STORE_DIAGNOSIS_ANALYST_CACHE),
                            java.time.Duration.ofDays(14), "analyst-cache");
                        // HTML 诊股报告：每次诊断一个新时间戳文件，无 TTL 会无限累积；
                        // 历史结论已存 JSONL，HTML 保留 90 天供回看
                        purged += purgeOlderThan(root.resolve(com.jujin.agent.data.StoragePaths.OUTPUTS_REPORTS),
                            java.time.Duration.ofDays(90), "report-html");
                        LOG.info("[cleanup] purged {} stale files", purged);
                        // H2 库空洞提示: MVStore 运行期无法在线回收, 超阈值时由下次启动
                        // 的 DbCompactHook 自动 SHUTDOWN COMPACT(阈值与 agent.db.compact-threshold-mb 一致)
                        long thresholdMb = Long.parseLong(cfg("agent.db.compact-threshold-mb", "8192"));
                        for (var dbFile : new String[] {
                                com.jujin.agent.data.StoragePaths.STORE_FUNDAMENTALS + ".mv.db",
                                "store/market.mv.db" }) {
                            var f = root.resolve(dbFile).toFile();
                            if (f.exists() && f.length() > thresholdMb * 1048576L) {
                                LOG.warn("[cleanup] {} 已膨胀至 {}MB(阈值 {}MB) — 下次重启将自动收缩",
                                    dbFile, f.length() / 1048576, thresholdMb);
                            }
                        }
                    } catch (Exception e) {
                        LOG.warn("[cleanup] failed: {}", e.getMessage());
                    }
                });

                mgr.start();
            }

            @Override
            public void stop(Container c) {
                try { c.get(ScheduleManager.class).stop(); } catch (Exception e) { LOG.warn("scheduler stop failed: {}", e.getMessage()); }
            }
        }).after("data.warmup");
    }

    /** Resolve a scheduler cron config: ConfigBootstrap.resolve(key) → UPPER_SNAKE 别名 → default。
     *  含点号的键（如 agent.scheduler.collect）在 env 中无法直接设置，故额外查 UPPER_SNAKE 别名。 */
    private static String cfg(String key, String def) {
        var v = ConfigBootstrap.resolve(key);
        if (v == null || v.isBlank()) v = ConfigBootstrap.resolve(key.replace('.', '_').toUpperCase());
        return (v != null && !v.isBlank()) ? v : def;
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
