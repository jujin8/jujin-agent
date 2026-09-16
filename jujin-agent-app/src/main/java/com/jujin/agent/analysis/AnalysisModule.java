package com.jujin.agent.analysis;

import com.jujin.agent.analyst.*;
import com.jujin.agent.analyst.analyst.*;
import com.jujin.agent.analyst.debate.*;
import com.jujin.agent.analyst.manager.ResearchManager;
import com.jujin.agent.quant.*;
import com.jujin.agent.quant.backtest.*;
import com.jujin.agent.data.store.LocalDataStore;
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

    /** 并行 DAG 线程池 — bind 期创建，agent.scheduler 钩子 stop 时关闭。 */
    private volatile java.util.concurrent.ExecutorService flowExecutor;

    @Override
    public void bind(Binder b) {
        // ── IoC bindings ──────────────────────────────────────
        b.bind(DiagnosisMemory.class).to(DiagnosisMemory.class);
        b.bind(DiagnosisStoreV2.class).to(DiagnosisStoreV2.class);
        b.bind(AiguQuantFactorSource.class).to(QuantAiguFactorSource.class);
        // 风格画像经容器级联解析（application.* / env / CLI / config.json 全可见；
        // 旧实现 bind 期走 ConfigBootstrap 快照，与 @Value("${AGENT_INVEST_STYLE:value}") 双源可分叉）
        b.bind(InvestStyleProfile.class).to(c ->
            InvestStyleProfile.of(c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class)
                .resolve("AGENT_INVEST_STYLE", "value")));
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

        // Override default FlowDriver with virtual-thread executor for parallel DAG nodes.
        // FlowModule 对同名 "default" 贡献打 warn 后替换（内置实现仅顺序执行）。
        // @bean 解析需要 FlowContainer，但 bind 期拿不到 Container — 用子类持有
        // volatile 引用，由 analysis.flowcontainer 钩子在启动期注入（首次 eval 前就绪）。
        // 旧实现传 null：任何 @bean 任务/条件必抛（现全图 39 节点皆 !marker 故潜伏）。
        var vtExecutor = Executors.newVirtualThreadPerTaskExecutor();
        this.flowExecutor = vtExecutor;
        var vtDriver = new ContainerLateFlowDriver(vtExecutor);
        b.contribute(FlowDriver.class).add("default", vtDriver);
        b.contribute(RuntimeHook.class).add("analysis.flowcontainer", new RuntimeHook() {
            @Override public void start(Container c) {
                vtDriver.setContainer(c.get(com.jujin.freeway.flow.FlowContainer.class));
            }
        });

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
        // 就绪态每次探测从容器级联现算（含运行时补 key，无需重启；旧实现 bind 期快照）
        b.bind(com.jujin.freeway.http.filter.HealthCheck.class).to(c ->
            new AnalysisHealthCheck(c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class))).primary();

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
                var ex = flowExecutor;
                if (ex != null) ex.shutdown();  // 关并行 DAG 线程池（虚线程无常驻占用，shutdown 防关闭后误提交）
            }
        }).after("data.warmup");
    }

    /** Health check — LLM readiness + market coverage. Replaces former lambda binding. */
    public static final class AnalysisHealthCheck implements com.jujin.freeway.http.filter.HealthCheck {
        private final com.jujin.freeway.ioc.symbol.SymbolSource symbols;
        public AnalysisHealthCheck(com.jujin.freeway.ioc.symbol.SymbolSource symbols) { this.symbols = symbols; }
        @Override public Map<String, Object> check() {
            // 每次探测现算（AgentConfigLoader 已把 DEEPSEEK 回退烘焙进 LLM_API_KEY，
            // 这里只查正统键即可覆盖全部来源）
            boolean ready = false;
            try {
                String v = symbols.resolve("LLM_API_KEY", null);
                ready = v != null && !v.isBlank();
            } catch (Exception e) {
                LOG.debug("health readiness resolve failed: {}", e.getMessage());
            }
            var m = new LinkedHashMap<String, Object>();
            m.put("ready", ready);
            m.put("markets", "CN,US,HK");
            return m;
        }
    }

    /**
     * 并行 DAG 驱动 — {@link FlowDriverDefault} + 启动期注入的 {@link com.jujin.freeway.flow.FlowContainer}。
     *
     * <p>bind 期拿不到 Container，贡献值必须当时构造；容器引用改由
     * {@code analysis.flowcontainer} 钩子在首次 eval 前注入。钩子未运行就遇到
     * {@code @bean} 时回落到父类行为（清晰报错而非 NPE）。
     */
    static final class ContainerLateFlowDriver extends FlowDriverDefault {
        private volatile com.jujin.freeway.flow.FlowContainer lateContainer;

        ContainerLateFlowDriver(java.util.concurrent.ExecutorService executor) {
            super(null, executor);
        }

        void setContainer(com.jujin.freeway.flow.FlowContainer container) {
            this.lateContainer = container;
        }

        @Override
        protected com.jujin.freeway.flow.FlowContainer container() {
            var c = lateContainer;
            return c != null ? c : super.container();
        }
    }

}
