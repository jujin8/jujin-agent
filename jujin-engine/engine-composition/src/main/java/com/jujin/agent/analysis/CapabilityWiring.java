package com.jujin.agent.analysis;

import com.jujin.agent.scheduler.ScheduleManager;
import com.jujin.freeway.ioc.Binder;

/**
 * 能力池与工具面 —— agent 手里"能做什么"的全部来源。
 *
 * <h2>bind 与 contribute 必须成对</h2>
 * 能力类既要 bind（让容器能构造它，供 {@code AbilityCatalog} 读取），
 * 又要 contribute 到 {@code Ability}（让它进能力池）。**只 bind 不 contribute
 * 是常见错误**：类能构造、日志一切正常，但能力池是空的，agent 手里没有工具
 * —— 与"分析师只 bind 不 contribute"是同一类错误，都不报错。
 * 启动后可用 {@code GET /api/abilities} 核对数量。
 *
 * <p>本块还包含会话/调度/账本这些"能力依赖的支撑 Bean"。它们放在这里而不是
 * 各能力的模块里，是因为能力模块（abilities）不依赖 app：调度触发、会话存储
 * 都是 app 侧实现，能力只认接口。
 */
final class CapabilityWiring {

    void bind(Binder b) {
        // ScheduleManager 常驻绑定（调度器不依赖 LLM；路由在 web/HttpModule 常驻注册）
        b.bind(ScheduleManager.class).to(ScheduleManager.class);
        // 事件盯盘：只读复核执行器 + 合并/去重服务 + 数据源扫描器
        b.bind(com.jujin.agent.watch.WatchReviewer.class)
            .to(com.jujin.agent.watch.WatchReviewAgent.class);
        b.bind(com.jujin.agent.watch.WatchService.class)
            .to(com.jujin.agent.watch.WatchService.class);
        b.bind(com.jujin.agent.watch.WatchScanner.class)
            .to(com.jujin.agent.watch.WatchScanner.class);
        // 轻工具集（agent 的工具面）：只用已有服务，零 LLM 成本
        b.bind(com.jujin.agent.abilities.market.MarketAbility.class)
            .to(com.jujin.agent.abilities.market.MarketAbility.class);
        b.bind(com.jujin.agent.abilities.capital.CapitalAbility.class)
            .to(com.jujin.agent.abilities.capital.CapitalAbility.class);
        b.bind(com.jujin.agent.abilities.valuation.ValuationAbility.class)
            .to(com.jujin.agent.abilities.valuation.ValuationAbility.class);
        b.bind(com.jujin.agent.market.collect.EventBackfillStateStore.class)
            .to(com.jujin.agent.market.collect.InMemoryEventBackfillStateStore.class);
        b.bind(com.jujin.agent.market.collect.EventBackfillService.class)
            .to(com.jujin.agent.market.collect.EventBackfillService.class);
        b.bind(com.jujin.agent.market.port.EventBackfillPort.class)
            .to(com.jujin.agent.market.collect.EventBackfillService.class);
        b.bind(com.jujin.agent.abilities.events.EventsAbility.class)
            .to(com.jujin.agent.abilities.events.EventsAbility.class);
        // 网络/文档工具（web_fetch / doc_search / web_search）
        // 外部搜索：默认 DeepSeek（免费）；无可用密钥时显式降级到财经新闻/Bing
        b.bind(com.jujin.agent.content.search.WebSearch.class)
            .to(com.jujin.agent.content.search.WebSearch.class);
        // 站点配方：内置样例 + config.json 的 websearch.sites 覆盖
        b.bind(com.jujin.agent.content.search.SiteRepository.class)
            .to(com.jujin.agent.content.search.EmptySiteRepository.class);
        b.bind(com.jujin.agent.content.search.SiteRegistry.class)
            .to(com.jujin.agent.content.search.SiteRegistry.class);
        b.bind(com.jujin.agent.content.fetch.WebFetcher.class)
            .to(com.jujin.agent.content.fetch.WebFetcher.class);
        // 抓取的第二条通道：WEBFETCH_PROVIDER=local|deepseek（默认 local）。
        // 与搜索同一套 DeepSeek 凭据；没 key 时通道自己回退到本地并 WARN。
        b.bind(com.jujin.agent.content.fetch.DeepSeekFetchProvider.class)
            .to(com.jujin.agent.content.fetch.DeepSeekFetchProvider.class);
        b.bind(com.jujin.agent.content.fetch.FetchChannel.class)
            .to(com.jujin.agent.content.fetch.FetchChannel.class);
        // ── 证据源（docs/information-acquisition-design.md）──
        // 来源只有两类（web/local），RAG 是取用方式；网关统一做前视防护与"未配置"判定。
        b.bind(com.jujin.agent.content.evidence.WebSearchSource.class)
            .to(com.jujin.agent.content.evidence.WebSearchSource.class);
        b.bind(com.jujin.agent.content.evidence.WebFetchSource.class)
            .to(com.jujin.agent.content.evidence.WebFetchSource.class);
        b.bind(com.jujin.agent.content.evidence.LocalCorpusSource.class)
            .to(com.jujin.agent.content.evidence.LocalCorpusSource.class);
        b.contribute(com.jujin.agent.runtime.evidence.EvidenceSource.class)
            .addDeferred(com.jujin.agent.content.evidence.WebSearchSource.class);
        b.contribute(com.jujin.agent.runtime.evidence.EvidenceSource.class)
            .addDeferred(com.jujin.agent.content.evidence.WebFetchSource.class);
        b.contribute(com.jujin.agent.runtime.evidence.EvidenceSource.class)
            .addDeferred(com.jujin.agent.content.evidence.LocalCorpusSource.class);
        // 本地结构化数据（行情/财务/新闻）与历史记忆
        b.bind(com.jujin.agent.market.evidence.MarketDataSource.class)
            .to(com.jujin.agent.market.evidence.MarketDataSource.class);
        b.bind(com.jujin.agent.assess.evidence.MemorySource.class)
            .to(com.jujin.agent.assess.evidence.MemorySource.class);
        b.bind(com.jujin.agent.market.evidence.NewsSource.class)
            .to(com.jujin.agent.market.evidence.NewsSource.class);
        b.contribute(com.jujin.agent.runtime.evidence.EvidenceSource.class)
            .addDeferred(com.jujin.agent.market.evidence.MarketDataSource.class);
        b.contribute(com.jujin.agent.runtime.evidence.EvidenceSource.class)
            .addDeferred(com.jujin.agent.assess.evidence.MemorySource.class);
        b.contribute(com.jujin.agent.runtime.evidence.EvidenceSource.class)
            .addDeferred(com.jujin.agent.market.evidence.NewsSource.class);
        b.bind(com.jujin.agent.runtime.evidence.EvidenceGateway.class)
            .to(com.jujin.agent.runtime.evidence.EvidenceGateway.class);
        b.bind(com.jujin.agent.content.docs.DocumentStore.class)
            .to(com.jujin.agent.content.docs.DocumentStore.class);
        b.bind(com.jujin.agent.content.docs.DocSearchStore.class)
            .to(com.jujin.agent.content.docs.DocSearchStore.class);
        b.bind(com.jujin.agent.abilities.web.WebAbility.class)
            .to(com.jujin.agent.abilities.web.WebAbility.class);
        // 投喂箱 + 文档工具（read_document：不传 name 列举，传 name 读取）
        b.bind(com.jujin.agent.content.docs.InboxStore.class)
            .to(com.jujin.agent.content.docs.InboxStore.class);
        // PDF 抽取：PDFBox 只读嵌入文字（不做 OCR；扫描件由 DocumentExtractor 显式降级）。
        b.bind(com.jujin.agent.content.docs.PdfTextExtractor.class)
            .to(com.jujin.agent.content.docs.PdfBoxTextExtractor.class);
        // 扫描件 OCR：视觉模型未接入前保持显式降级，不把空正文当已读取。
        b.bind(com.jujin.agent.content.docs.PdfOcrExtractor.class)
            .to(c -> com.jujin.agent.content.docs.PdfOcrExtractor.UNAVAILABLE);
        b.bind(com.jujin.agent.abilities.document.DocumentAbility.class)
            .to(com.jujin.agent.abilities.document.DocumentAbility.class);
        // 报告草稿（内存）+ 存档（用户决定）
        b.bind(com.jujin.agent.content.docs.ReportStore.class)
            .to(com.jujin.agent.content.docs.ReportStore.class);
        b.bind(com.jujin.agent.content.docs.ContentIndexAuditor.class)
            .to(com.jujin.agent.content.docs.ContentIndexAuditor.class);
        b.bind(com.jujin.agent.content.docs.IndexRepair.class)
            .to(com.jujin.agent.content.docs.IndexRepair.class);
        b.bind(com.jujin.agent.abilities.report.ReportAbility.class)
            .to(com.jujin.agent.abilities.report.ReportAbility.class);
        // 深挖 run 的默认执行策略：local/无独立 worker 的装配回退到进程内虚拟线程；
        // cloud 的 Postgres durable queue 绑定为 primary 覆盖这里（见 AgentCloudModule）。
        b.bind(com.jujin.agent.runtime.run.RunJobDispatch.class)
            .to(c -> com.jujin.agent.runtime.run.RunJobDispatch.INLINE);
        b.bind(com.jujin.agent.runtime.run.RunJobSubmissionPort.class)
            .to(c -> com.jujin.agent.runtime.run.RunJobSubmissionPort.INLINE);
        b.bind(com.jujin.agent.runtime.job.JobStoreSubmissionPort.class)
            .to(c -> com.jujin.agent.runtime.job.JobStoreSubmissionPort.INLINE);
        // 诊断工具化（deep_diagnosis）—— 把 39 节点 DAG 交到 agent 手里
        // 深挖的 run 服务：提交即返回（DiagnosisAbility 的 full 档依赖它）
        b.bind(com.jujin.agent.assess.run.DiagnosisRunService.class)
            .to(c -> new com.jujin.agent.assess.run.DiagnosisRunService(
                c.get(com.jujin.agent.assess.engine.DiagnosisPort.class),
                c.get(com.jujin.agent.runtime.run.RunStore.class),
                c.get(com.jujin.agent.runtime.run.RunCancellations.class),
                c.get(com.jujin.agent.storage.object.ObjectStoragePort.class),
                c.get(com.jujin.agent.runtime.run.RunJobDispatch.class),
                c.get(com.jujin.agent.runtime.run.RunJobSubmissionPort.class),
                () -> c.get(com.jujin.agent.assess.agent.AgentDiagnosis.class)));
        // LLM 历史重放的异步编排：提交即返回 runId，结果落对象存储。
        b.bind(com.jujin.agent.assess.run.DiagnosisReplayRunService.class)
            .to(com.jujin.agent.assess.run.DiagnosisReplayRunService.class);
        b.bind(com.jujin.agent.abilities.diagnosis.DiagnosisAbility.class)
            .to(com.jujin.agent.abilities.diagnosis.DiagnosisAbility.class);
        b.bind(com.jujin.agent.abilities.portfolio.PortfolioAbility.class)
            .to(com.jujin.agent.abilities.portfolio.PortfolioAbility.class);
        // 会话事件总线（SSE 推送 + 断线按 seq 续传）
        b.bind(com.jujin.agent.harness.session.SessionHub.class)
            .to(com.jujin.agent.harness.session.SessionHub.class);
        // 一轮对话的执行器：状态收尾 / 心跳 / 取消
        b.bind(com.jujin.agent.harness.loop.TurnRunner.class)
            .to(com.jujin.agent.harness.loop.TurnRunner.class);
        b.bind(com.jujin.agent.harness.loop.SessionStatusService.class)
            .to(com.jujin.agent.harness.loop.SessionStatusService.class);
        // 一轮对话的**唯一装配点**（策略/记录/失败判定）—— 同步与异步入口都走它
        b.bind(com.jujin.agent.harness.loop.TurnFactory.class)
            .to(com.jujin.agent.harness.loop.TurnFactory.class);
        b.bind(com.jujin.agent.harness.loop.TurnQueue.class)
            .to(com.jujin.agent.harness.loop.TurnQueue.class);
        b.bind(com.jujin.agent.harness.loop.SteerMailbox.class)
            .to(com.jujin.agent.harness.loop.SteerMailbox.class);
        // 独立于 turn 的用户问题（事件流折叠；不新增会话元数据表）
        b.bind(com.jujin.agent.harness.question.PendingQuestions.class)
            .to(com.jujin.agent.harness.question.PendingQuestions.class);
        b.bind(com.jujin.agent.harness.approval.PendingApprovals.class)
            .to(com.jujin.agent.harness.approval.PendingApprovals.class);
        // 回测决策落库（每日成交 → decision_ledger）
        b.bind(com.jujin.agent.analysis.event.BacktestLedgerWriter.class)
            .to(com.jujin.agent.analysis.event.BacktestLedgerWriter.class);
        // 启动时把上次没跑完的排队输入捡回来（恢复即暂停，等用户显式继续）
        b.bind(com.jujin.agent.harness.loop.QueueRecovery.class)
            .to(com.jujin.agent.harness.loop.QueueRecovery.class);
        // 异步一轮（提交即返回；进度走事件流）与 会话级授权
        b.bind(com.jujin.agent.harness.loop.AsyncTurns.class)
            .to(com.jujin.agent.harness.loop.AsyncTurns.class);
        b.bind(com.jujin.agent.harness.loop.AsyncRunningStore.class)
            .to(com.jujin.agent.harness.loop.InMemoryAsyncRunningStore.class);
        b.bind(com.jujin.agent.harness.loop.AsyncSlotStore.class)
            .to(c -> new com.jujin.agent.harness.loop.InMemoryAsyncSlotStore(
                com.jujin.agent.harness.loop.AsyncTurns.MAX_CONCURRENT));
        b.bind(com.jujin.agent.effects.ApprovalGrants.class)
            .to(c -> new com.jujin.agent.effects.ApprovalGrants(
                c.get(com.jujin.agent.effects.ApprovalGrantStore.class)));
        b.bind(com.jujin.agent.effects.ApprovalGrantStore.class)
            .to(com.jujin.agent.effects.InMemoryApprovalGrantStore.class);
        b.bind(com.jujin.agent.harness.loop.TurnLeaseStore.class)
            .to(com.jujin.agent.harness.loop.InMemoryTurnLeaseStore.class);
        // 能力层：能力目录（能力 → 工具）。新增能力只需实现 Ability 并注册为 Bean。
        b.bind(com.jujin.agent.harness.ability.AbilityCatalog.class)
            .to(com.jujin.agent.harness.ability.AbilityCatalog.class);
        // ── 能力池：**全部能力**都要 contribute 进来 ──
        // 只 bind 不 contribute 是常见错误：类能构造，但能力池是空的，
        // 于是 agent 手里没有工具（而日志里一切正常）。启动后可用 GET /api/abilities 核对数量。
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.market.MarketAbility.class);
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.selection.SelectionAbility.class);
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.capital.CapitalAbility.class);
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.valuation.ValuationAbility.class);
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.events.EventsAbility.class);
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.web.WebAbility.class);
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.document.DocumentAbility.class);
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.report.ReportAbility.class);
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.diagnosis.DiagnosisAbility.class);
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.portfolio.PortfolioAbility.class);
        // 决策账本回填：把"当时的判断"变成"可度量的结果"
        // 账户私有库解析器（每账户一个 account.db）—— 归因/账本都挂在它上面
        b.bind(com.jujin.agent.judgment.LedgerBackfill.class)
            .to(com.jujin.agent.judgment.LedgerBackfill.class);
        // 产品命令：Web/TUI 与 Agent Tool 共用的执行入口。
        // 首个命令是账本回填；命令实现只在 app 组合根注册，能力层只认 CommandBus 接口。
        b.bind(com.jujin.agent.command.CommandAuditStore.class)
            .to(com.jujin.agent.command.CommandAuditStore.class);
        b.bind(com.jujin.agent.runtime.command.CommandBus.class)
            .to(c -> {
                var bus = new com.jujin.agent.command.SimpleCommandBus(
                    c.get(com.jujin.agent.command.CommandAuditStore.class));
                bus.register(com.jujin.agent.command.LedgerBackfillCommand.DESCRIPTOR,
                    new com.jujin.agent.command.LedgerBackfillCommand(
                        c.get(com.jujin.agent.judgment.LedgerBackfill.class)));
                bus.register(com.jujin.agent.command.RefreshCalibrationCommand.DESCRIPTOR,
                    new com.jujin.agent.command.RefreshCalibrationCommand(
                        c.get(com.jujin.agent.judgment.LedgerStats.class)));
                bus.register(com.jujin.agent.command.ExportAccuracyReportCommand.DESCRIPTOR,
                    new com.jujin.agent.command.ExportAccuracyReportCommand(
                        c.get(com.jujin.agent.judgment.LedgerStats.class),
                        c.get(com.jujin.agent.judgment.LedgerBackfill.class)));
                return bus;
            });
        b.bind(com.jujin.agent.judgment.LedgerStats.class)
            .to(com.jujin.agent.judgment.LedgerStats.class);
        b.bind(com.jujin.agent.abilities.trackrecord.TrackRecordAbility.class)
            .to(com.jujin.agent.abilities.trackrecord.TrackRecordAbility.class);
        // 回测任务的**唯一编排点**：提交、校验、并发闸、择时阈值默认值、持久化。
        // BacktestAbility 与 HTTP 的 POST /api/backtest/run 都走它 —— 此前两条路各自
        // 组装 engine/信号源/择时门，阈值默认值也是两份（C2 收敛）。
        b.bind(com.jujin.agent.quant.backtest.BacktestJobService.class)
            .to(com.jujin.agent.quant.backtest.BacktestJobService.class);
        b.bind(com.jujin.agent.abilities.backtest.BacktestAbility.class)
            .to(com.jujin.agent.abilities.backtest.BacktestAbility.class);
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.backtest.BacktestAbility.class);
        // 画像能力：ProfileFacts 只是把旧状态机翻成"一句人话 + 明确状态"。
        // 画像相关 Bean **归本模块**（ProfileAbility 依赖它们；AppModule 只是使用方）。
        // 一处 owner：否则两个模块都绑会 "Multiple services match"，
        // 而只在 AppModule 绑则只装配 AnalysisModule 的场景（如管线装配测试）会缺依赖。
        b.bind(com.jujin.agent.account.profile.ProfileFacts.class)
            .to(com.jujin.agent.account.profile.ProfileFacts.class);
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.profile.ProfileAbility.class);
        // 决策复盘：**我准不准**（与"你是谁"的画像不同主体，故独立成能力）
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.trackrecord.TrackRecordAbility.class);
        // ── 长期记忆（跨会话）──────────────────────────────────────
        // 存储放 storage（harness 与 abilities 都要读它，只有 storage 是谁都依赖、
        // 自己不依赖任何人的那一层）；抽取器放 abilities（它要调模型）。
        b.bind(com.jujin.agent.storage.memory.AgentMemoryRepository.class)
            .to(com.jujin.agent.storage.memory.InMemoryAgentMemoryRepository.class);
        b.bind(com.jujin.agent.storage.memory.AgentMemoryStore.class)
            .to(com.jujin.agent.storage.memory.AgentMemoryStore.class);
        b.bind(com.jujin.agent.storage.memory.AgentMemoryPort.class)
            .to(com.jujin.agent.storage.memory.AgentMemoryStore.class);
        b.bind(com.jujin.agent.abilities.memory.MemoryAbility.class)
            .to(com.jujin.agent.abilities.memory.MemoryAbility.class);
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.memory.MemoryAbility.class);
        b.bind(com.jujin.agent.assess.memory.MemoryExtractor.class)
            .to(com.jujin.agent.assess.memory.MemoryExtractor.class);
        // 语义补漏：默认关闭（agent.memory.rerank=false），实测召回+4%但精度-25%，见类注释
        b.bind(com.jujin.agent.assess.memory.MemoryReranker.class)
            .to(com.jujin.agent.assess.memory.MemoryReranker.class);
        // 数据运维：让 agent **自己把数据补齐**（先查覆盖度，再按需刷新）
        // 公开库分家（quote/reference/factor）之后，"该刷哪个、够不够用"是判断而非触发，所以进能力池而不是只留 HTTP 接口
        b.bind(com.jujin.agent.market.service.DailyBriefing.class)
            .to(com.jujin.agent.market.service.DailyBriefing.class);
        b.bind(com.jujin.agent.abilities.support.dataops.DataCoverage.class)
            .to(com.jujin.agent.abilities.support.dataops.DataCoverage.class);
        b.bind(com.jujin.agent.market.source.MarketDataRefreshService.class)
            .to(com.jujin.agent.market.source.MarketDataRefreshService.class);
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
        // 因子年度归档维护：agent 工具 archive_factor 的后端（storage 侧实现，条件检查+写锁）
        // L0 数据校验 DataL0Check 已由 ScheduledTasks 路径注册（容器可解析），这里不重复绑定
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.dataops.DataOpsAbility.class);
        // 用户定时任务：存储/触发在 app 侧，能力只认接口（abilities 不依赖 app）
        b.bind(com.jujin.agent.scheduler.ScheduleStore.class)
            .to(com.jujin.agent.scheduler.ScheduleStore.class);
        b.bind(com.jujin.agent.scheduler.port.ScheduleStorePort.class)
            .to(com.jujin.agent.scheduler.ScheduleStore.class);
        b.bind(com.jujin.agent.scheduler.ScheduleService.class)
            .to(com.jujin.agent.scheduler.ScheduleService.class);
        b.bind(com.jujin.agent.abilities.automation.AutomationAbility.Schedules.class)
            .to(com.jujin.agent.scheduler.ScheduleService.class);
        b.bind(com.jujin.agent.ledger.store.PlaybookStore.class)
            .to(com.jujin.agent.ledger.store.PlaybookStore.class);
        b.bind(com.jujin.agent.storage.port.PlaybookPort.class)
            .to(c -> c.get(com.jujin.agent.ledger.store.PlaybookStore.class));
        b.bind(com.jujin.agent.judgment.PlaybookGenerator.class)
            .to(com.jujin.agent.judgment.PlaybookGenerator.class);
        b.bind(com.jujin.agent.judgment.io.LedgerImport.class)
            .to(com.jujin.agent.judgment.io.LedgerImport.class);
        b.bind(com.jujin.agent.scheduler.PreCondition.class)
            .to(com.jujin.agent.scheduler.PreCondition.class);
        b.bind(com.jujin.agent.scheduler.ScheduleRunner.class)
            .to(com.jujin.agent.scheduler.ScheduleRunner.class);
        b.bind(com.jujin.agent.scheduler.ScheduleLoop.class)
            .to(com.jujin.agent.scheduler.ScheduleLoop.class);
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.automation.AutomationAbility.class);
        // 系统状态：模型健康（只读缓存，不主动联网、不输出密钥）
        b.bind(com.jujin.agent.abilities.system.SystemAbility.class)
            .to(com.jujin.agent.abilities.system.SystemAbility.class);
        b.contribute(com.jujin.agent.runtime.tool.Ability.class)
            .addDeferred(com.jujin.agent.abilities.system.SystemAbility.class);
        // 至此能力池 = 12 个能力（market/web/document/report/diagnosis/portfolio/backtest/
        //                       profile/trackrecord/dataops/automation/system）
    }
}
