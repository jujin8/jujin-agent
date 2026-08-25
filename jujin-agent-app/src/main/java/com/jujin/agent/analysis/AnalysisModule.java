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
import com.jujin.agent.scheduler.ScheduledTasks;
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
        // LLM readiness — 仅供健康检查上报；组件恒注册（blank-key 客户端可安全
        // 构造），HTTP 层由 LlmGateFilter 统一 503，不再按 ready 分叉绑定。
        boolean ready = ConfigBootstrap.resolveApiKey() != null;

        // ── IoC bindings ──────────────────────────────────────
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

        // ── LLM 域组件绑定 — 恒注册（blank-key 客户端可安全构造；HTTP 层由
        //    LlmGateFilter 统一门控，此处不再按 ready 分叉）─────────────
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
        b.bind(PlanMaker.class).to(PlanMaker.class);
        b.bind(TradePlanner.class).to(TradePlanner.class);
        b.bind(PmDecider.class).to(PmDecider.class);
        b.bind(DataAssembler.class).to(DataAssembler.class);
        b.bind(QualityGuard.class).to(QualityGuard.class);
        b.bind(ReflectionEngine.class).to(ReflectionEngine.class);
        b.bind(GraphSetup.class).to(GraphSetup.class);
        b.bind(SearchRouter.class).to(SearchRouter.class);
        b.bind(DiagnosisReplayService.class).to(DiagnosisReplayService.class);
        // LLM client bindings (fast / deep / thinking)
        b.bind(LlmClient.class).id("fast").to(LlmClientDefault.FastLlmClient.class).primary();
        b.bind(LlmClient.class).id("deep").to(LlmClientDefault.DeepLlmClient.class);
        b.bind(LlmClient.class).id("thinking").to(LlmClientDefault.ThinkingLlmClient.class);

        // ── LLM health check (aggregated at /health) ─────────
        b.bind(com.jujin.freeway.http.filter.HealthCheck.class).to(new AnalysisHealthCheck(ready)).primary();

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
                mgr.register("collect", ScheduledTasks.cfg("agent.scheduler.collect", "30 15 * * 1-5"),
                    () -> ScheduledTasks.collect(c));

                // ── weekly-collect: 定期全量重采（兜底 drift 检测漏报的小比例分红/跳空<板上限）──
                mgr.register("weekly-collect", ScheduledTasks.cfg("agent.scheduler.weekly-collect", "0 14 * * 6"),
                    () -> ScheduledTasks.weeklyCollect(c));

                // ── batch: full quantitative scoring + recommendations ──
                mgr.register("batch", ScheduledTasks.cfg("agent.scheduler.batch", "0 17 * * 1-5"),
                    () -> ScheduledTasks.batch(c));

                // ── reflect: resolve pending memory entries ──
                mgr.register("reflect", ScheduledTasks.cfg("agent.scheduler.reflect", "0 6 * * 1-5"),
                    () -> ScheduledTasks.reflect(c));

                // ── cleanup: purge old checkpoints + stale outputs ──
                // 修复：注释声明"cleanup 0 3 * * *"但从未注册 → 检查点/批量输出/节点缓存
                // 无限累积。TTL：checkpoint 1 天；batch 输出 / 回测快照 / 节点缓存 /
                // 分析师会话缓存 14 天。
                mgr.register("cleanup", ScheduledTasks.cfg("agent.scheduler.cleanup", "0 3 * * *"),
                    () -> ScheduledTasks.cleanup(c));

                mgr.start();
            }

            @Override
            public void stop(Container c) {
                try { c.get(ScheduleManager.class).stop(); } catch (Exception e) { LOG.warn("scheduler stop failed: {}", e.getMessage()); }
            }
        }).after("data.warmup");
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
