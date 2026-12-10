package com.jujin.agent.analysis;

import com.jujin.agent.local.market.wiring.DataModule;
import com.jujin.agent.session.SessionModule;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowDriver;
import com.jujin.freeway.flow.FlowInterceptor;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.filter.HealthCheck;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.freeway.ioc.RuntimeHook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import com.jujin.agent.local.market.adapter.CailianPressNewsAdapter;
import com.jujin.agent.local.market.adapter.CninfoAnnouncementAdapter;
import com.jujin.agent.local.market.adapter.DabanAdapter;
import com.jujin.agent.local.market.adapter.DbKLineAdapter;
import com.jujin.agent.local.market.adapter.EastMoneyFundamentalsAdapter;
import com.jujin.agent.local.market.adapter.EastMoneyNewsAdapter;
import com.jujin.agent.local.market.adapter.FundFlowAdapter;
import com.jujin.agent.local.market.adapter.FuyaoDataAdapter;
import com.jujin.agent.local.market.adapter.GubaSentimentAdapter;
import com.jujin.agent.local.market.adapter.InfowayFundamentalsAdapter;
import com.jujin.agent.local.market.adapter.InfowayMarketSentimentAdapter;
import com.jujin.agent.local.market.collect.MarginAdapter;
import com.jujin.agent.local.market.adapter.SignalDataAdapter;
import com.jujin.agent.local.market.adapter.SinaKLineAdapter;
import com.jujin.agent.local.market.adapter.SinaQuoteAdapter;
import com.jujin.agent.local.market.adapter.TencentFqKLineAdapter;
import com.jujin.agent.local.market.adapter.TencentQuoteAdapter;
import com.jujin.agent.local.market.adapter.TickFlowKLineAdapter;
import com.jujin.agent.local.market.adapter.VolumePriceFundFlowAdapter;
import com.jujin.agent.local.market.adapter.YahooKLineAdapter;

/**
 * 装配形状守护 —— 把 {@code AnalysisModule} / {@code DataModule} 拆成 {@code *Wiring}
 * 之后，"容器里到底有什么、按什么顺序"变成可断言的对象。
 *
 * <p>为什么需要：C3 把 116 处 bind+contribute 从一个文件搬到六个文件。搬错一行
 * （少 contribute 一个能力、把适配器顺序弄反）**不会让任何现有测试变红** ——
 * 能力池少一个 = agent 少一个工具，适配器顺序变了 = 线上静默换数据源。
 * 这个测试盯的正是这些"不报错的错误"。
 *
 * <p>顺序断言只在 {@link SourceAdapter} 上做：它的注册顺序就是**降级优先级**
 * （同类数据先试谁），其余 Extension 的顺序不承载语义。
 */
class ModuleAssemblyShapeTest {

    @TempDir
    Path home;

    private String originalUserHome;

    @BeforeEach
    void redirect() {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        System.setProperty("freeway.db.url", StoragePaths.sqliteUrl(home.resolve("shape.db")));
        System.setProperty("freeway.db.username", StoragePaths.SQLITE_USER);
    }

    @AfterEach
    void restore() {
        System.clearProperty("freeway.db.url");
        System.clearProperty("freeway.db.username");
        if (originalUserHome != null) System.setProperty("user.home", originalUserHome);
    }

    /** 装配一次（不 start，不占端口）。StoragePaths 已指向真实根时跳过，防污染。 */
    private Container assemble() {
        var realHome = Path.of(originalUserHome);
        var sharesReal = StoragePaths.home().equals(realHome.resolve(".jujin-agent"));
        assumeTrue(!sharesReal, "StoragePaths 指到真实私有根，跳过");
        // 必须带上 AppModule：钩子顺序校验要看得见**全量**钩子
        // （data.warmup 声明了 after("app.events")，而 app.events 注册在 AppModule 里）。
        // 少装一个模块时 validateOrdering 会把"模块没装"报成"id 拼错"。
        return Freeway.create(new com.jujin.agent.local.AppModule(),
            new DbModule(), new DataModule(), new SessionModule(), new AnalysisModule(), new FlowModule());
    }

    /**
     * 各项 contribution 的数量。
     *
     * <p>数字变化本身不可怕，可怕的是**没人注意到它变了**。能力数少一个 =
     * agent 少一个工具，且不报错；这正是 C3 拆分最容易犯的错。
     */
    @Test
    void contributionCountsArePinned() {
        try (var c = assemble()) {
            // 20 = 行情/选股/资金/估值/事件/网络/文档/报告/诊断/组合/回测/画像/复盘/
            //      数据运维/定时/记忆 + 系统状态 + 本地盯盘 + 本地数据回填 + 本地运行观测。
            // 产品命令已并入 trackrecord（2026-11-30）。
            // 加能力必须同时改这里，否则"少一个工具"没人会发现。
            assertEquals(20, c.extension(com.jujin.agent.runtime.tool.Ability.class).asMap().size(),
                "能力池数量变了 —— 分析/数据域各 *Wiring 是否有 contribute 漏掉？");

            var catalog = c.get(com.jujin.agent.harness.ability.AbilityCatalog.class);
            var specs = catalog.registryFor(
                com.jujin.agent.runtime.tool.AbilityContext.local("CN")).specs();
            assertEquals(77, specs.size(), "工具数变了 —— 检查归并/注册是否漏项");
            var names = specs.stream().map(com.jujin.agent.runtime.core.ToolSpec::name).toList();
            assertTrue(names.containsAll(java.util.List.of(
                "stock_event_research", "sector_event_research", "aigu_signal_study",
                "read_report", "read_document", "data_status", "schedule_set_enabled",
                "list_strategies", "get_quotes", "get_task_status", "get_task_result",
                "cancel_task", "get_watch_status", "get_data_backfill", "control_data_backfill",
                "schedule_run", "get_channel_pressure", "get_model_usage", "get_command_audit")));
            assertTrue(java.util.Collections.disjoint(names, java.util.List.of(
                "stock_events", "event_impact", "sector_event_impact", "sector_event_ranking",
                "list_reports", "list_inbox", "data_coverage", "data_update_status",
                "schedule_pause", "schedule_resume", "get_backtest_capacity",
                "stock_event_study", "batch_score", "industry_valuation",
                "get_sector_heat", "get_watchlist_quotes", "get_quote",
                "get_backtest_result", "cancel_backtest", "run_status", "run_result",
                "run_cancel")), "旧工具名不应再出现：" + names);
            assertEquals(7, c.extension(com.jujin.agent.assess.analyst.Analyst.class).asMap().size(),
                "分析师数量变了 —— ResearchManager 靠 List<Analyst> 拿可追问对象");
            var strategies = c.extension(com.jujin.agent.quant.contract.StrategyPlugin.class);
            assertEquals(4, strategies.asMap().size(),
                "策略插件数量变了（生产注册表只放生产策略；实验不注册）");
            assertEquals(Set.of("momentum", "value", "garp", "aigu"),
                strategies.asMap().values().stream()
                    .map(com.jujin.agent.quant.contract.StrategyPlugin::id)
                    .collect(java.util.stream.Collectors.toSet()),
                "生产策略 id 变了；实验策略不得注册");
            assertEquals(20, c.extension(SourceAdapter.class).all().size(),
                "数据源适配器数量变了");
            assertEquals(6, c.extension(com.jujin.agent.market.store.TopicCache.class).all().size(),
                "topic 缓存数量变了");
            assertEquals(1, c.extension(FlowDriver.class).all().size(), "FlowDriver 应恰好一个（default）");
            assertEquals(2, c.extension(FlowInterceptor.class).all().size(), "拦截器链应是 diagnosis + 归因");
        }
    }

    /**
     * 调度器的行情任务必须能从容器取到 —— 漏绑时任务每次运行才报错，
     * 启动和装配测试都不会红（2026-11 的 collect/weekly-collect 实际踩过）。
     */
    @Test
    void schedulerMarketTasksAreBound() {
        try (var c = assemble()) {
            assertNotNull(c.get(com.jujin.agent.local.market.collect.MarketCollectionTasks.class),
                "MarketCollectionTasks 未注册：scheduler collect/weekly-collect 会全部失败");
            assertNotNull(c.get(com.jujin.agent.quant.precompute.PrecomputeTasks.class),
                "PrecomputeTasks 未注册：collect 的 precompute sync 会失败");
            assertNotNull(c.get(com.jujin.agent.local.storage.maintenance.RetentionSweep.class),
                "RetentionSweep 未注册：cleanup 会失败");
        }
    }

    /**
     * 适配器顺序 = 降级优先级 —— 动了顺序等于静默换数据源。
     *
     * <p>头两条与 K 线前两条尤其关键：{@code TencentFqKLine} 在前是"前复权、
     * 唯一持久化源"，{@code DbKLine} 紧随其后让回测/展示优先读本地。
     */
    @Test
    void adapterOrderIsFallbackPriority() {
        try (var c = assemble()) {
            var actual = c.extension(SourceAdapter.class).all().stream()
                .map(a -> a.getClass().getSimpleName()).toList();
            assertEquals(List.of(
                "TencentQuoteAdapter", "SinaQuoteAdapter",
                "TencentFqKLineAdapter", "DbKLineAdapter",
                "TickFlowKLineAdapter", "SinaKLineAdapter", "YahooKLineAdapter",
                "CailianPressNewsAdapter", "EastMoneyNewsAdapter", "GubaSentimentAdapter",
                "EastMoneyFundamentalsAdapter", "FundFlowAdapter", "VolumePriceFundFlowAdapter",
                "SignalDataAdapter", "CninfoAnnouncementAdapter",
                "InfowayFundamentalsAdapter", "InfowayMarketSentimentAdapter",
                "FuyaoDataAdapter", "DabanAdapter", "MarginAdapter"), actual);
        }
    }

    /** 两个模块贡献的启动钩子都还在（拆文件时最容易漏掉整块）。 */
    @Test
    void runtimeHooksAreStillRegistered() {
        try (var c = assemble()) {
            var names = c.extension(RuntimeHook.class).asMap().keySet();
            for (var hook : List.of(
                "analysis.runtime-config", "analysis.graph.warmup", "analysis.contract-mode",
                "agent.scheduler",
                "data.warmup", "data.infoway-enrich", "data.cache.shutdown")) {
                assertTrue(names.contains(hook), "启动钩子缺失: " + hook + "（实际: " + names + "）");
            }
        }
    }

    /**
     * 钩子的 {@code before()/after()} 引用**必须全部解析成功**。
     *
     * <p>这条在生产里由启动期把关（{@code HookLifecycle} 会调
     * {@code Extension.validateOrdering()}，未知 id 直接**拒绝启动**）；
     * 但本测试走的是 ioc 层 {@code Freeway.create}，不会执行钩子生命周期，
     * 于是"写错一个 id"在测试里完全静默 —— 直到有人真去启动才发现。
     *
     * <p>调一次 validateOrdering 把这道检查搬回测试期。关停顺序是有语义的
     * （入口先停、缓存后关），顺序声明写错等于关停又退回"碰运气"。
     */
    @Test
    void runtimeHookOrderingReferencesResolve() {
        try (var c = assemble()) {
            assertDoesNotThrow(() -> c.extension(RuntimeHook.class).validateOrdering(),
                "钩子 before/after 引用了不存在的 id —— 生产环境会启动失败");
        }
    }

    /** 跨模块的关键 Bean 都能解析（拆文件时 bind 目标写错会在这里现形）。 */
    @Test
    void keyBeansResolve() {
        try (var c = assemble()) {
            for (var type : List.<Class<?>>of(
                com.jujin.agent.assess.engine.DiagnosisEngine.class,
                com.jujin.agent.assess.engine.DiagnosisPort.class,
                com.jujin.agent.quant.factor.FactorEngine.class,
                com.jujin.agent.quant.backtest.BacktestJobService.class,
                com.jujin.agent.local.storage.db.KlineStore.class,
                com.jujin.agent.local.market.service.QuoteService.class,
                com.jujin.agent.local.storage.account.AccountStore.class,
                com.jujin.agent.market.source.MarketDataFeed.class,
                com.jujin.agent.harness.session.SessionHub.class,
                com.jujin.agent.harness.loop.TurnExecution.class,
                com.jujin.agent.harness.ability.AbilityCatalog.class,
                com.jujin.agent.scheduler.ScheduleManager.class,
                HealthCheck.class)) {
                assertNotNull(c.get(type), "无法解析: " + type.getName());
            }
            // 三档 LLM 客户端必须都在（缺一档 → 对应节点静默降级）
            assertNotNull(c.get(com.jujin.agent.llm.LlmClient.class, "fast"));
            assertNotNull(c.get(com.jujin.agent.llm.LlmClient.class, "deep"));
            assertNotNull(c.get(com.jujin.agent.llm.LlmClient.class, "thinking"));
        }
    }
}
