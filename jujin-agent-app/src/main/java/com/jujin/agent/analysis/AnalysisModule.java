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
import com.jujin.freeway.ioc.symbol.SymbolSpec;
import com.jujin.freeway.flow.FlowInterceptor;

import java.time.LocalDate;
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

    /** 契约校验模式：QUIET|WARN|ERROR（analysis.contract-mode 钩子消费）。 */
    private static final SymbolSpec<String> CONTRACT_MODE =
        SymbolSpec.of("agent.pipeline.contract-mode", String.class, "WARN", v -> v);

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
        // 艾古选股：把实际买入条件（五条件合取）并入选股输出
        b.bind(AiguSelectionService.class).to(AiguSelectionService.class);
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
        b.bind(com.jujin.agent.support.portfolio.PortfolioService.class).to(com.jujin.agent.support.portfolio.PortfolioService.class);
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
        // 形态还原实验通道（2026-10-20 量化方案）：与 aigu 同权重、只换买入门控。
        // 非生产策略，采纳与否由 12 起点网格结论决定。
        strategyContribution.add(com.jujin.agent.quant.strategy.AiguBasePlugin.class);
        strategyContribution.add(com.jujin.agent.quant.strategy.AiguNhbPlugin.class);
        // 强势回调续涨（第一方正式策略，2026-10-21）：真实打法用自己的名字
        strategyContribution.add(com.jujin.agent.quant.strategy.PullbackPlugin.class);

        // 覆盖默认 FlowDriver：虚线程 executor 供 PARALLEL 分支并发
        //（贡献同名 "default" 时 FlowModule warn 后替换）。v3 词汇表封闭，
        // @name 解析归 driver — TaskGraphDriver 的 handler 表由 GraphSetup
        // 在首诊前装配，引擎加载后不可变；SSE 拦截器按 v3 要求在 bind 期贡献成链。
        var vtExecutor = Executors.newVirtualThreadPerTaskExecutor();
        this.flowExecutor = vtExecutor;
        var graphDriver = new TaskGraphDriver(vtExecutor);
        b.bind(TaskGraphDriver.class).to(c -> graphDriver);
        b.contribute(FlowDriver.class).add("default", graphDriver);
        b.contribute(FlowInterceptor.class).add("diagnosis", new DiagnosisInterceptor());
        // 归因拦截器用 Class 形式贡献 —— 由容器注入 AttributionStore；
        // 且它与 SSE 监听器无关（DiagnosisInterceptor 在 listener==null 时早退，
        // 批量/回测/定时这些最需要成本数据的路径恰恰没有 listener）
        b.contribute(FlowInterceptor.class)
            .add(com.jujin.agent.analyst.NodeAttributionInterceptor.class);

        // ScheduleManager 常驻绑定（调度器不依赖 LLM；路由在 web/HttpModule 常驻注册）
        b.bind(ScheduleManager.class).to(ScheduleManager.class);
        // 轻工具集（agent 的工具面）：只用已有服务，零 LLM 成本
        b.bind(com.jujin.agent.abilities.market.MarketAbility.class)
            .to(com.jujin.agent.abilities.market.MarketAbility.class);
        // 网络/文档工具（web_fetch / doc_search / web_search）
        b.bind(com.jujin.agent.data.web.WebFetcher.class)
            .to(com.jujin.agent.data.web.WebFetcher.class);
        b.bind(com.jujin.agent.data.web.DocumentStore.class)
            .to(com.jujin.agent.data.web.DocumentStore.class);
        b.bind(com.jujin.agent.data.web.DocSearchStore.class)
            .to(com.jujin.agent.data.web.DocSearchStore.class);
        b.bind(com.jujin.agent.abilities.web.WebAbility.class)
            .to(com.jujin.agent.abilities.web.WebAbility.class);
        // 投喂箱 + 文档工具（list_inbox / read_document）
        b.bind(com.jujin.agent.data.web.InboxStore.class)
            .to(com.jujin.agent.data.web.InboxStore.class);
        // PDF 抽取接缝：当前绑占位实现（显式降级）。
        // 联网后加 org.apache.pdfbox:pdfbox 并改成 .to(PdfBoxTextExtractor.class) 即可。
        b.bind(com.jujin.agent.data.web.PdfTextExtractor.class)
            .to(c -> com.jujin.agent.data.web.PdfTextExtractor.UNAVAILABLE);
        b.bind(com.jujin.agent.abilities.document.DocumentAbility.class)
            .to(com.jujin.agent.abilities.document.DocumentAbility.class);
        // 报告草稿（内存）+ 存档（用户决定）
        b.bind(com.jujin.agent.data.web.ReportStore.class)
            .to(com.jujin.agent.data.web.ReportStore.class);
        b.bind(com.jujin.agent.abilities.report.ReportAbility.class)
            .to(com.jujin.agent.abilities.report.ReportAbility.class);
        // 诊断工具化（deep_diagnosis）—— 把 39 节点 DAG 交到 agent 手里
        b.bind(com.jujin.agent.abilities.diagnosis.DiagnosisAbility.class)
            .to(com.jujin.agent.abilities.diagnosis.DiagnosisAbility.class);
        b.bind(com.jujin.agent.abilities.portfolio.PortfolioAbility.class)
            .to(com.jujin.agent.abilities.portfolio.PortfolioAbility.class);
        // 脚本宿主（GraalJS）：把已有工具串成流程，"改"落在搭接上
        b.bind(com.jujin.agent.harness.script.ScriptTool.class)
            .to(com.jujin.agent.harness.script.ScriptTool.class);
        // 会话事件总线（SSE 推送 + 断线按 seq 续传）
        b.bind(com.jujin.agent.harness.session.SessionHub.class)
            .to(com.jujin.agent.harness.session.SessionHub.class);
        // 一轮对话的执行器：状态收尾 / 心跳 / 取消
        b.bind(com.jujin.agent.harness.loop.TurnRunner.class)
            .to(com.jujin.agent.harness.loop.TurnRunner.class);
        // 异步一轮（提交即返回；进度走事件流）与 会话级授权
        b.bind(com.jujin.agent.harness.loop.AsyncTurns.class)
            .to(com.jujin.agent.harness.loop.AsyncTurns.class);
        b.bind(com.jujin.agent.harness.approval.ApprovalGrants.class)
            .to(com.jujin.agent.harness.approval.ApprovalGrants.class);
        // 能力层：能力目录（能力 → 工具）。新增能力只需实现 Ability 并注册为 Bean。
        b.bind(com.jujin.agent.harness.ability.AbilityCatalog.class)
            .to(com.jujin.agent.harness.ability.AbilityCatalog.class);
        // ── 能力池：**全部 8 个能力**都要 contribute 进来 ──
        // 只 bind 不 contribute 是常见错误：类能构造，但能力池是空的，
        // 于是 agent 手里没有工具（而日志里一切正常）。启动后可用 GET /api/abilities 核对数量。
        b.contribute(com.jujin.agent.runtime.Ability.class)
            .add(com.jujin.agent.abilities.market.MarketAbility.class);
        b.contribute(com.jujin.agent.runtime.Ability.class)
            .add(com.jujin.agent.abilities.web.WebAbility.class);
        b.contribute(com.jujin.agent.runtime.Ability.class)
            .add(com.jujin.agent.abilities.document.DocumentAbility.class);
        b.contribute(com.jujin.agent.runtime.Ability.class)
            .add(com.jujin.agent.abilities.report.ReportAbility.class);
        b.contribute(com.jujin.agent.runtime.Ability.class)
            .add(com.jujin.agent.abilities.diagnosis.DiagnosisAbility.class);
        b.contribute(com.jujin.agent.runtime.Ability.class)
            .add(com.jujin.agent.abilities.portfolio.PortfolioAbility.class);
        // 决策账本回填：把"当时的判断"变成"可度量的结果"
        // 账户私有库解析器（每账户一个 account.db）—— 归因/账本都挂在它上面
        b.bind(com.jujin.agent.data.db.AccountDatabases.class)
            .to(com.jujin.agent.data.db.AccountDatabases.class);
        b.bind(com.jujin.agent.abilities.support.ledger.LedgerBackfill.class)
            .to(com.jujin.agent.abilities.support.ledger.LedgerBackfill.class);
        b.bind(com.jujin.agent.abilities.support.ledger.LedgerStats.class)
            .to(com.jujin.agent.abilities.support.ledger.LedgerStats.class);
        b.bind(com.jujin.agent.abilities.trackrecord.TrackRecordAbility.class)
            .to(com.jujin.agent.abilities.trackrecord.TrackRecordAbility.class);
        // 回测运行登记表（提交-查询形态的句柄表；内存，重启即失效）
        b.bind(com.jujin.agent.abilities.backtest.BacktestRuns.class)
            .to(com.jujin.agent.abilities.backtest.BacktestRuns.class);
        b.contribute(com.jujin.agent.runtime.Ability.class)
            .add(com.jujin.agent.abilities.backtest.BacktestAbility.class);
        // 画像能力：ProfileFacts 只是把旧状态机翻成"一句人话 + 明确状态"。
        // 画像相关 Bean **归本模块**（ProfileAbility 依赖它们；AppModule 只是使用方）。
        // 一处 owner：否则两个模块都绑会 "Multiple services match"，
        // 而只在 AppModule 绑则只装配 AnalysisModule 的场景（如管线装配测试）会缺依赖。
        b.bind(com.jujin.agent.abilities.support.profile.UserProfileStore.class)
            .to(com.jujin.agent.abilities.support.profile.UserProfileStore.class);
        b.bind(com.jujin.agent.abilities.support.profile.ProfileFacts.class)
            .to(com.jujin.agent.abilities.support.profile.ProfileFacts.class);
        b.contribute(com.jujin.agent.runtime.Ability.class)
            .add(com.jujin.agent.abilities.profile.ProfileAbility.class);
        // 决策复盘：**我准不准**（与"你是谁"的画像不同主体，故独立成能力）
        b.contribute(com.jujin.agent.runtime.Ability.class)
            .add(com.jujin.agent.abilities.trackrecord.TrackRecordAbility.class);
        // 数据运维：让 agent **自己把数据补齐**（先查覆盖度，再按需刷新）
        // 五个库分家之后，"该刷哪个、够不够用"是判断而非触发，所以进能力池而不是只留 HTTP 接口
        b.bind(com.jujin.agent.abilities.support.briefing.DailyBriefing.class)
            .to(com.jujin.agent.abilities.support.briefing.DailyBriefing.class);
        b.bind(com.jujin.agent.abilities.support.dataops.DataCoverage.class)
            .to(com.jujin.agent.abilities.support.dataops.DataCoverage.class);
        b.bind(com.jujin.agent.abilities.support.dataops.DataRefreshService.class)
            .to(com.jujin.agent.abilities.support.dataops.DataRefreshService.class);
        // 进度查询：abilities 不依赖 app，故用函数注入（app 侧的 TaskProgress 是实际数据源）
        b.bind(com.jujin.agent.abilities.support.dataops.DataUpdateStatus.class)
            .to(c -> new com.jujin.agent.abilities.support.dataops.DataUpdateStatus(
                id -> com.jujin.agent.scheduler.TaskProgress.snapshot(id).toMap(),
                () -> {
                    var m = new java.util.LinkedHashMap<String, java.util.Map<String, Object>>();
                    com.jujin.agent.scheduler.TaskProgress.all()
                        .forEach((k, v) -> m.put(k, v.toMap()));
                    return m;
                }));
        b.contribute(com.jujin.agent.runtime.Ability.class)
            .add(com.jujin.agent.abilities.dataops.DataOpsAbility.class);
        // 用户定时任务：存储/触发在 app 侧，能力只认接口（abilities 不依赖 app）
        b.bind(com.jujin.agent.data.db.ScheduleStore.class)
            .to(com.jujin.agent.data.db.ScheduleStore.class);
        b.bind(com.jujin.agent.scheduler.ScheduleService.class)
            .to(com.jujin.agent.scheduler.ScheduleService.class);
        b.bind(com.jujin.agent.abilities.automation.AutomationAbility.Schedules.class)
            .to(com.jujin.agent.scheduler.ScheduleService.class);
        b.bind(com.jujin.agent.data.db.PlaybookStore.class)
            .to(com.jujin.agent.data.db.PlaybookStore.class);
        b.bind(com.jujin.agent.abilities.support.ledger.PlaybookGenerator.class)
            .to(com.jujin.agent.abilities.support.ledger.PlaybookGenerator.class);
        b.bind(com.jujin.agent.abilities.support.ledger.LedgerImport.class)
            .to(com.jujin.agent.abilities.support.ledger.LedgerImport.class);
        b.bind(com.jujin.agent.scheduler.PreCondition.class)
            .to(com.jujin.agent.scheduler.PreCondition.class);
        b.bind(com.jujin.agent.scheduler.ScheduleRunner.class)
            .to(com.jujin.agent.scheduler.ScheduleRunner.class);
        b.bind(com.jujin.agent.scheduler.ScheduleLoop.class)
            .to(com.jujin.agent.scheduler.ScheduleLoop.class);
        b.contribute(com.jujin.agent.runtime.Ability.class)
            .add(com.jujin.agent.abilities.automation.AutomationAbility.class);
        // 至此能力池 = 10 个能力（market/web/document/report/diagnosis/portfolio/backtest/profile/
        //                       trackrecord/dataops）
        // agent 路径：工具的唯一来源是能力池（与 shadow 同一份）
        b.bind(com.jujin.agent.harness.agent.AgentTurn.class).to(c -> {
            var llm = c.get(com.jujin.agent.analyst.LlmClient.class);
            String sysPrompt = "你是 A 股投资分析助手。可用工具是唯一的取数途径；"
                + "先查清事实再下结论，不确定就说不确定。";
            var model = llm == null ? null
                : new com.jujin.agent.analyst.runtime.LlmAgentModel(llm, sysPrompt);
            return new com.jujin.agent.harness.agent.AgentTurn(
                c.get(com.jujin.agent.harness.ability.AbilityCatalog.class), model,
                // 本地单用户默认全放行；接定时任务/脚本时改 readOnly() 或 confirmWrites()
                com.jujin.agent.runtime.ApprovalPolicy.permissive());
        });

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
        // **必须 contribute 到接口**：ResearchManager 靠 `List<Analyst>` 拿到可追问的分析师。
        // 只 bind 具体类是不够的 —— 那会让 list 为空，`ask_analyst` 变成"未知分析师（可用：）"，
        // 而且不报错。与"能力池漏 contribute"是同一类错误。
        b.contribute(com.jujin.agent.analyst.analyst.Analyst.class)
            .add(AnalystMarket.class);
        b.contribute(com.jujin.agent.analyst.analyst.Analyst.class)
            .add(AnalystFundamentals.class);
        b.contribute(com.jujin.agent.analyst.analyst.Analyst.class)
            .add(AnalystSentiment.class);
        b.contribute(com.jujin.agent.analyst.analyst.Analyst.class)
            .add(AnalystNews.class);
        b.contribute(com.jujin.agent.analyst.analyst.Analyst.class)
            .add(AnalystPolicy.class);
        b.contribute(com.jujin.agent.analyst.analyst.Analyst.class)
            .add(AnalystLockup.class);
        b.contribute(com.jujin.agent.analyst.analyst.Analyst.class)
            .add(AnalystHotMoney.class);
        b.bind(ResearchManager.class).to(ResearchManager.class);
        b.bind(DebateBullBear.class).to(DebateBullBear.class);
        b.bind(DebateRisk.class).to(DebateRisk.class);
        b.bind(DebateNeutral.class).to(DebateNeutral.class);
        b.bind(Observer.class).to(Observer.class);
        b.bind(AssumptionExtractor.class).to(AssumptionExtractor.class);
        b.bind(CatalystHunter.class).to(CatalystHunter.class);
        b.bind(CompletenessGate.class).to(CompletenessGate.class);

        b.bind(DiagnosisEngine.class).to(AnalyseGraph.class);
        // 能力层只依赖端口：挡在具体图后面，工具契约才能离线验证
        b.bind(com.jujin.agent.analyst.DiagnosisPort.class)
            .to(c -> com.jujin.agent.analyst.DiagnosisPort.of(
                c.get(com.jujin.agent.analyst.DiagnosisEngine.class)));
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
        // DAG 装配前移到启动期：图校验/handler 计划/契约校验的错配（rounds vs
        // 图、非法词汇）在 boot 响亮失败，不再潜伏到第一次诊断请求。
        b.contribute(RuntimeHook.class).add("analysis.graph.warmup", new RuntimeHook() {
            @Override public void start(Container c) { c.get(GraphSetup.class).ensureReady(); }
        });
        // 契约校验模式接配置（ERROR 档不再是无人配置的死代码）
        b.contribute(RuntimeHook.class).add("analysis.contract-mode", new RuntimeHook() {
            @Override public void start(Container c) {
                String v = c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class)
                    .resolve(CONTRACT_MODE);
                try {
                    PipelineContract.configure(
                        PipelineContract.Mode.valueOf(v.trim().toUpperCase(java.util.Locale.ROOT)));
                } catch (IllegalArgumentException e) {
                    LOG.warn("agent.pipeline.contract-mode='{}' 非法（QUIET|WARN|ERROR），回落 WARN", v);
                    PipelineContract.configure(PipelineContract.Mode.WARN);
                }
            }
        });

        b.contribute(RuntimeHook.class).add("agent.scheduler", new RuntimeHook() {

            @Override
            public void start(Container c) {
                var mgr = c.get(ScheduleManager.class);
                var cfg = c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class);

                // ── collect: full market stale-only K-line + sector + alerts ──
                mgr.register("collect", cfg.resolve("agent.scheduler.collect", "30 15 * * 1-5"),
                    () -> ScheduledTasks.collect(c));

                // ── weekly-collect: 定期全量重采（兜底 drift 检测漏报的小比例分红/跳空<板上限）──
                mgr.register("weekly-collect", cfg.resolve("agent.scheduler.weekly-collect", "0 14 * * 6"),
                    () -> ScheduledTasks.weeklyCollect(c));

                // ── batch: full quantitative scoring + recommendations ──
                mgr.register("batch", cfg.resolve("agent.scheduler.batch", "0 17 * * 1-5"),
                    () -> ScheduledTasks.batch(c));

                // ── reflect: resolve pending memory entries ──
                mgr.register("reflect", cfg.resolve("agent.scheduler.reflect", "0 6 * * 1-5"),
                    () -> ScheduledTasks.reflect(c));

                // ── cleanup: purge old checkpoints + stale outputs ──
                // 修复：注释声明"cleanup 0 3 * * *"但从未注册 → 检查点/批量输出/节点缓存
                // 无限累积。TTL：checkpoint 1 天；batch 输出 / 回测快照 / 节点缓存 /
                // 分析师会话缓存 14 天。
                mgr.register("cleanup", cfg.resolve("agent.scheduler.cleanup", "0 3 * * *"),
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
}
