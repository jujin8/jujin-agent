package com.jujin.agent.cloud.module;

import com.jujin.agent.cloud.adapter.archive.CloudObjectArchiver;
import com.jujin.agent.cloud.adapter.archive.CloudSessionArchiver;
import com.jujin.agent.cloud.adapter.auth.CloudAccountDirectory;
import com.jujin.agent.cloud.adapter.auth.CloudAuthFilter;


import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.account.port.WatchlistPort;
import com.jujin.agent.quant.portfolio.PortfolioPort;
import com.jujin.agent.quant.portfolio.PortfolioService;
import com.jujin.agent.storage.memory.AgentMemoryPort;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import com.jujin.agent.account.profile.UserProfilePort;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.agent.scheduler.port.ScheduleStorePort;
import com.jujin.agent.scheduler.port.SchedulerJobPort;
import com.jujin.agent.scheduler.port.SchedulerLeasePort;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.agent.runtime.run.RunJobSubmissionPort;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.runtime.job.JobStoreSubmissionPort;
import com.jujin.agent.effects.ApprovalGrantStore;
import com.jujin.agent.harness.loop.TurnLeaseStore;
import com.jujin.agent.harness.loop.AsyncRunningStore;
import com.jujin.agent.harness.loop.AsyncSlotStore;
import com.jujin.agent.harness.loop.AsyncTurns;
import com.jujin.agent.harness.loop.TurnQueue;
import com.jujin.agent.harness.loop.SteerMailbox;
import com.jujin.agent.assess.store.DiagnosisStorePort;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.ledger.port.AttributionStorePort;
import com.jujin.agent.storage.port.AccountDatabasePort;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.account.PostgresMemoryRepository;
import com.jujin.agent.cloud.store.account.PostgresPortfolioRepository;
import com.jujin.agent.cloud.store.account.PostgresAccountDatabases;
import com.jujin.agent.cloud.store.session.PostgresApprovalGrantStore;
import com.jujin.agent.cloud.store.session.PostgresAsyncRunningStore;
import com.jujin.agent.cloud.store.session.PostgresAsyncSlotStore;
import com.jujin.agent.cloud.store.account.PostgresAccountDirectory;
import com.jujin.agent.cloud.store.session.PostgresSessionStore;
import com.jujin.agent.cloud.store.session.PostgresSteerMailboxBackend;
import com.jujin.agent.cloud.store.session.PostgresTurnLeaseStore;
import com.jujin.agent.cloud.store.session.PostgresTurnQueueBackend;
import com.jujin.agent.cloud.store.diagnosis.PostgresDiagnosisStore;
import com.jujin.agent.cloud.store.scheduler.PostgresScheduleStore;
import com.jujin.agent.cloud.store.market.PostgresSectorHistory;
import com.jujin.agent.cloud.store.scheduler.PostgresSchedulerJobs;
import com.jujin.agent.cloud.store.scheduler.PostgresSchedulerLease;
import com.jujin.agent.cloud.store.job.PostgresRunJobQueue;
import com.jujin.agent.cloud.store.job.PostgresRunJobSubmission;
import com.jujin.agent.cloud.store.job.PostgresRunStore;
import com.jujin.agent.cloud.store.object.ObjectBatchScoreRepository;
import com.jujin.agent.cloud.store.object.ObjectBacktestResultRepository;
import com.jujin.agent.cloud.store.object.ObjectEventBackfillStateStore;
import com.jujin.agent.cloud.store.object.ObjectRecommendationStore;
import com.jujin.agent.cloud.store.diagnosis.PostgresCaliberStore;
import com.jujin.agent.cloud.store.market.PostgresFactorStore;
import com.jujin.agent.cloud.store.market.PostgresMarketSnapshotStore;
import com.jujin.agent.cloud.store.market.PostgresFundamentalStore;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.market.PostgresNewsStore;
import com.jujin.agent.cloud.store.market.PostgresAnnouncementStore;
import com.jujin.agent.cloud.store.market.PostgresValuationStore;
import com.jujin.agent.cloud.store.market.PostgresMarginStore;
import com.jujin.agent.cloud.store.market.PostgresFundFlowStore;
import com.jujin.agent.cloud.store.market.PostgresConsensusStore;
import com.jujin.agent.cloud.store.market.PostgresSectorStore;
import com.jujin.agent.cloud.store.market.PostgresKlineStore;
import com.jujin.agent.cloud.store.market.CloudFactorCatalog;
import com.jujin.agent.cloud.store.market.CloudDataRetention;
import com.jujin.agent.cloud.store.market.PostgresKlineWriter;
import com.jujin.agent.cloud.store.market.AdjFactorPointCache;
import com.jujin.agent.cloud.store.market.PostgresAdjFactorStore;
import com.jujin.agent.cloud.store.market.PostgresAdjFactorWriter;
import com.jujin.agent.cloud.store.market.CloudBarPartitionManager;
import com.jujin.agent.cloud.store.object.CloudStorageStats;
import com.jujin.agent.cloud.store.market.CloudBarPartitionMigrator;
import com.jujin.agent.cloud.store.object.CloudObjectStorage;
import com.jujin.agent.cloud.store.job.PostgresJobStore;
import com.jujin.agent.cloud.store.job.PostgresJobStoreSubmission;
import com.jujin.agent.cloud.store.account.PostgresUserProfileStore;
import com.jujin.agent.cloud.store.account.PostgresWatchlistStore;
import com.jujin.agent.app.SharedAppModule;
import com.jujin.agent.runtime.config.HostProfile;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;

/**
 * cloud profile 的模块装配 —— 与 local 共用业务装配，但**不注册 local API 路由和 local 过滤器**。
 *
 * <ul>
 *   <li>身份入口：{@link CloudAuthFilter}（内部 JWT → RequestContext）；</li>
 *   <li>账户目录：{@link CloudAccountDirectory}（只认 JWT 里的账户，不读本地文件）；</li>
 *   <li>内部路由：由 {@code cloud/http/CloudInternalHttpModule} 独立注册 {@code /internal/v1/*}；
 *       复用的 handler 仍走同一套应用服务，但不再把 local 的 {@code /api/**} 带进 cloud。</li>
 * </ul>
 *
 * <p>cloud 入口仍包含 {@code DataModule}/{@code SessionModule} 的本地具体绑定（行情、账户元数据、
 * 调度等），但账户私有状态端口已用 Postgres 实现覆盖：Watchlist/Portfolio/Memory/Session/
 * DiagnosisStore/DiagnosisMemory/Alert/NodeDetail。
 * 其余仍走本地实现的端口/具体类，后续按同一方式替换。
 */
public final class AgentCloudModule implements ModuleEx {

    private final SharedAppModule shared = new SharedAppModule();
    private final boolean withBffAuth;

    /** API/测试默认：注册 BFF 内部 JWT 过滤器。 */
    public AgentCloudModule() {
        this(true);
    }

    /** Runner 不接收 BFF 请求，因此不注册 CloudAuthFilter，也不要求 JWT secret。 */
    public AgentCloudModule(boolean withBffAuth) {
        this.withBffAuth = withBffAuth;
    }

    @Override
    public void bind(Binder binder) {
        binder.bind(HostProfile.class).to(c -> HostProfile.cloud());
        binder.bind(AccountDirectoryPort.class).id("postgres")
            .to(PostgresAccountDirectory.class).primary();
        binder.bind(AccountDatabasePort.class).id("postgres")
            .to(PostgresAccountDatabases.class).primary();
        binder.bind(AttributionStore.class).id("postgres")
            .to(c -> new AttributionStore(c.get(AccountDatabasePort.class)))
            .primary();
        binder.bind(AttributionStorePort.class).id("postgres")
            .to(c -> c.get(AttributionStore.class)).primary();
        binder.bind(com.jujin.agent.storage.maintenance.FactorArchiveMaintenancePort.class)
            .to(c -> (dryRun, keepYears, precomputeRunning) ->
                new com.jujin.agent.storage.maintenance.FactorArchiveMaintenancePort.Report(
                    com.jujin.agent.storage.maintenance.FactorArchiveMaintenancePort.Outcome.NOOP,
                    dryRun, keepYears == null ? 0 : keepYears, java.util.List.of(), java.util.List.of(),
                    java.util.List.of(), -1, -1, -1,
                    "cloud 因子归档由对象存储/数据库生命周期任务负责，本进程不执行本地归档。"));
        binder.bind(CloudDatabase.class).to(CloudDatabase.class);
        binder.bind(WatchlistPort.class).id("postgres")
            .to(PostgresWatchlistStore.class).primary();
        binder.bind(AsyncRunningStore.class).id("postgres")
            .to(PostgresAsyncRunningStore.class).primary();
        binder.bind(AsyncSlotStore.class).id("postgres")
            .to(c -> new PostgresAsyncSlotStore(c.get(CloudDatabase.class),
                AsyncTurns.MAX_CONCURRENT)).primary();
        binder.bind(TurnQueue.class).id("postgres")
            .to(c -> new TurnQueue(new PostgresTurnQueueBackend(c.get(CloudDatabase.class))))
            .primary();
        binder.bind(SteerMailbox.class).id("postgres")
            .to(c -> new SteerMailbox(new PostgresSteerMailboxBackend(c.get(CloudDatabase.class))))
            .primary();
        binder.bind(TurnLeaseStore.class).id("postgres")
            .to(PostgresTurnLeaseStore.class).primary();
        binder.bind(ApprovalGrantStore.class).id("postgres")
            .to(PostgresApprovalGrantStore.class).primary();
        binder.bind(com.jujin.agent.effects.ApprovalGrants.class)
            .to(c -> new com.jujin.agent.effects.ApprovalGrants(
                c.get(ApprovalGrantStore.class))).primary();
        binder.bind(com.jujin.agent.quant.portfolio.PortfolioRepository.class).id("postgres")
            .to(c -> new PostgresPortfolioRepository(c.get(CloudDatabase.class))).primary();
        binder.bind(PortfolioPort.class).id("postgres")
            .to(c -> c.get(PortfolioService.class))
            .primary();
        binder.bind(com.jujin.agent.storage.memory.AgentMemoryRepository.class).id("postgres")
            .to(c -> new PostgresMemoryRepository(c.get(CloudDatabase.class))).primary();
        binder.bind(AgentMemoryPort.class).id("postgres")
            .to(c -> c.get(AgentMemoryStore.class))
            .primary();
        binder.bind(PostgresSessionStore.class).to(PostgresSessionStore.class);
        binder.bind(SessionStorePort.class).id("postgres")
            .to(c -> c.get(PostgresSessionStore.class)).primary();
        binder.contribute(RuntimeHook.class).addDeferred(CloudSessionArchiver.class);
        binder.contribute(RuntimeHook.class).addDeferred(CloudObjectArchiver.class);
        binder.bind(UserProfilePort.class).id("postgres")
            .to(PostgresUserProfileStore.class).primary();
        binder.bind(ScheduleStorePort.class).id("postgres")
            .to(PostgresScheduleStore.class).primary();
        // 基础设施调度：副本级选主 + 任务级互斥/run 账本。local 的内存实现
        // 在 AnalysisModule 中非 primary 绑定，这里覆盖为多副本语义。
        binder.bind(SchedulerLeasePort.class).id("postgres")
            .to(PostgresSchedulerLease.class).primary();
        binder.bind(SchedulerJobPort.class).id("postgres")
            .to(PostgresSchedulerJobs.class).primary();
        // 长任务 run 账本：deep_diagnosis 提交后，任意副本都能查询/取消。
        binder.bind(RunStore.class).id("postgres")
            .to(PostgresRunStore.class).primary();
        // 深挖/长任务的 durable 执行队列：API 入队，CloudRunner 领取。
        binder.bind(PostgresRunJobQueue.class).to(PostgresRunJobQueue.class);
        binder.bind(RunJobDispatch.class).id("postgres")
            .to(c -> c.get(PostgresRunJobQueue.class)).primary();
        // run + queue 同事务提交：避免 QUEUED run 没有对应 job 的孤儿窗口。
        binder.bind(PostgresRunJobSubmission.class).to(PostgresRunJobSubmission.class);
        binder.bind(RunJobSubmissionPort.class).id("postgres")
            .to(c -> c.get(PostgresRunJobSubmission.class)).primary();
        binder.bind(JobStore.class).id("postgres")
            .to(PostgresJobStore.class).primary();
        binder.bind(PostgresJobStoreSubmission.class).to(PostgresJobStoreSubmission.class);
        binder.bind(JobStoreSubmissionPort.class).id("postgres")
            .to(c -> c.get(PostgresJobStoreSubmission.class)).primary();
        binder.bind(DiagnosisStorePort.class).id("postgres")
            .to(c -> new PostgresDiagnosisStore(c.get(CloudDatabase.class),
                c.get(AttributionStorePort.class), c.get(java.time.Clock.class)))
            .primary();
        binder.bind(com.jujin.agent.assess.store.NodeDetailStore.class).id("postgres")
            .to(com.jujin.agent.cloud.store.diagnosis.PostgresNodeDetailStore.class).primary();
        binder.bind(com.jujin.agent.assess.store.DiagnosisMemoryStore.class).id("postgres")
            .to(com.jujin.agent.cloud.store.diagnosis.PostgresDiagnosisMemoryStore.class).primary();
        binder.bind(com.jujin.agent.account.service.AlertService.class)
            .to(com.jujin.agent.account.service.AlertService.class);
        binder.bind(com.jujin.agent.account.port.AlertStorePort.class).id("postgres")
            .to(com.jujin.agent.cloud.store.account.PostgresAlertStore.class).primary();
        binder.bind(com.jujin.agent.cloud.store.object.PostgresObjectStorage.class)
            .to(com.jujin.agent.cloud.store.object.PostgresObjectStorage.class);
        binder.bind(com.jujin.agent.cloud.store.object.CloudObjectStorage.class)
            .to(com.jujin.agent.cloud.store.object.CloudObjectStorage.class);
        binder.bind(com.jujin.agent.storage.object.ObjectStoragePort.class).id("cloud")
            .to(c -> c.get(com.jujin.agent.cloud.store.object.CloudObjectStorage.class)).primary();
        // 批量评分结果跨 API/Worker 共享；local 的文件实现仍是默认绑定。
        binder.bind(ObjectBatchScoreRepository.class).to(ObjectBatchScoreRepository.class);
        binder.bind(com.jujin.agent.quant.score.BatchScoreRepository.class)
            .id("object").to(c -> c.get(ObjectBatchScoreRepository.class)).primary();
        binder.bind(ObjectRecommendationStore.class).to(ObjectRecommendationStore.class);
        binder.bind(com.jujin.agent.quant.score.RecommendationStore.class)
            .id("object").to(c -> c.get(ObjectRecommendationStore.class)).primary();
        binder.bind(PostgresSectorHistory.class).to(PostgresSectorHistory.class);
        binder.bind(com.jujin.agent.quant.factor.SectorHistoryPort.class)
            .id("postgres").to(c -> c.get(PostgresSectorHistory.class)).primary();
        binder.bind(ObjectEventBackfillStateStore.class).to(ObjectEventBackfillStateStore.class);
        binder.bind(com.jujin.agent.market.collect.EventBackfillStateStore.class)
            .id("object").to(c -> c.get(ObjectEventBackfillStateStore.class)).primary();
        binder.bind(ObjectBacktestResultRepository.class).to(ObjectBacktestResultRepository.class);
        binder.bind(com.jujin.agent.quant.backtest.BacktestResultRepository.class)
            .id("object").to(c -> c.get(ObjectBacktestResultRepository.class)).primary();
        // 预计算/回测共享数据面：因子、技术指标、每日快照、市场上下文、口径标记。
        binder.bind(PostgresFactorStore.class).to(PostgresFactorStore.class);
        binder.bind(com.jujin.agent.storage.port.FactorStorePort.class)
            .id("postgres").to(c -> c.get(PostgresFactorStore.class)).primary();
        binder.bind(com.jujin.agent.storage.port.FactorMaintenancePort.class)
            .id("postgres").to(c -> c.get(PostgresFactorStore.class)).primary();
        binder.bind(com.jujin.agent.storage.port.FactorWriteSessionPort.class)
            .id("postgres").to(c -> c.get(PostgresFactorStore.class)).primary();
        binder.bind(com.jujin.agent.runtime.maintenance.PublicDataMaintenancePort.class)
            .id("postgres").to(c -> c.get(CloudDataRetention.class)).primary();
        binder.bind(com.jujin.agent.market.collect.DataBackfillReadPorts.class)
            .id("postgres").to(c -> new com.jujin.agent.market.collect.DataBackfillReadPorts(
                c.get(PostgresNewsStore.class), c.get(PostgresFundamentalStore.class),
                c.get(PostgresFundFlowStore.class), c.get(PostgresAnnouncementStore.class),
                c.get(PostgresConsensusStore.class))).primary();
        binder.bind(PostgresMarketSnapshotStore.class).to(PostgresMarketSnapshotStore.class);
        binder.bind(com.jujin.agent.storage.port.MarketSnapshotPort.class)
            .id("postgres").to(c -> c.get(PostgresMarketSnapshotStore.class)).primary();
        binder.bind(PostgresCaliberStore.class).to(PostgresCaliberStore.class);
        binder.bind(com.jujin.agent.storage.port.CaliberPort.class)
            .id("postgres").to(c -> c.get(PostgresCaliberStore.class)).primary();
        // 公共数据版本化导入：先打通财报读路径，其他 reference 表沿用同一套 ingest/version。
        binder.bind(CloudDataVersionStore.class).to(CloudDataVersionStore.class);
        binder.bind(CloudFactorCatalog.class).to(CloudFactorCatalog.class);
        binder.bind(CloudDataRetention.class).to(CloudDataRetention.class);
        binder.bind(CloudStorageStats.class).to(CloudStorageStats.class);
        binder.bind(CloudBarPartitionMigrator.class).to(CloudBarPartitionMigrator.class);
        binder.bind(PostgresFundamentalStore.class).to(PostgresFundamentalStore.class);
        binder.bind(com.jujin.agent.storage.port.FundamentalPort.class)
            .id("postgres").to(c -> c.get(PostgresFundamentalStore.class)).primary();
        binder.bind(com.jujin.agent.storage.port.FundamentalStorePort.class)
            .id("postgres").to(c -> c.get(PostgresFundamentalStore.class)).primary();
        // Phase 2：K 线/复权因子读 active ingest；quote 写入仍待 writer 阶段。
        binder.bind(PostgresKlineStore.class).to(PostgresKlineStore.class);
        binder.bind(com.jujin.agent.storage.port.KlineReadPort.class)
            .id("postgres").to(c -> c.get(PostgresKlineStore.class)).primary();
        binder.bind(com.jujin.agent.storage.port.KlineMaintenancePort.class)
            .id("postgres").to(c -> c.get(PostgresKlineStore.class)).primary();
        binder.bind(PostgresKlineWriter.class).to(PostgresKlineWriter.class);
        binder.bind(com.jujin.agent.storage.port.KlineWritePort.class)
            .id("postgres").to(c -> c.get(PostgresKlineWriter.class)).primary();
        binder.bind(CloudBarPartitionManager.class).to(CloudBarPartitionManager.class);
        binder.bind(AdjFactorPointCache.class).to(AdjFactorPointCache.class);
        binder.bind(PostgresAdjFactorStore.class).to(PostgresAdjFactorStore.class);
        binder.bind(com.jujin.agent.storage.port.AdjFactorPort.class)
            .id("postgres").to(c -> c.get(PostgresAdjFactorStore.class)).primary();
        binder.bind(PostgresAdjFactorWriter.class).to(PostgresAdjFactorWriter.class);
        binder.bind(com.jujin.agent.storage.port.AdjFactorWritePort.class)
            .id("postgres").to(c -> c.get(PostgresAdjFactorWriter.class)).primary();
        // Phase 1b：reference payload 读端口切 active ingest；在线写仍待 writer 阶段。
        binder.bind(PostgresNewsStore.class).to(PostgresNewsStore.class);
        binder.bind(com.jujin.agent.storage.port.NewsPort.class)
            .id("postgres").to(c -> c.get(PostgresNewsStore.class)).primary();
        binder.bind(com.jujin.agent.storage.port.NewsWritePort.class)
            .id("postgres").to(c -> c.get(PostgresNewsStore.class)).primary();
        binder.bind(PostgresAnnouncementStore.class).to(PostgresAnnouncementStore.class);
        binder.bind(com.jujin.agent.storage.port.AnnouncementPort.class)
            .id("postgres").to(c -> c.get(PostgresAnnouncementStore.class)).primary();
        binder.bind(com.jujin.agent.storage.port.AnnouncementWritePort.class)
            .id("postgres").to(c -> c.get(PostgresAnnouncementStore.class)).primary();
        binder.bind(PostgresValuationStore.class).to(PostgresValuationStore.class);
        binder.bind(com.jujin.agent.storage.port.ValuationPort.class)
            .id("postgres").to(c -> c.get(PostgresValuationStore.class)).primary();
        binder.bind(com.jujin.agent.market.port.ValuationWritePort.class)
            .id("postgres").to(c -> c.get(PostgresValuationStore.class)).primary();
        binder.bind(PostgresMarginStore.class).to(PostgresMarginStore.class);
        binder.bind(com.jujin.agent.storage.port.MarginPort.class)
            .id("postgres").to(c -> c.get(PostgresMarginStore.class)).primary();
        binder.bind(com.jujin.agent.market.port.MarginWritePort.class)
            .id("postgres").to(c -> c.get(PostgresMarginStore.class)).primary();
        binder.bind(PostgresFundFlowStore.class).to(PostgresFundFlowStore.class);
        binder.bind(com.jujin.agent.storage.port.FundFlowPort.class)
            .id("postgres").to(c -> c.get(PostgresFundFlowStore.class)).primary();
        binder.bind(com.jujin.agent.storage.port.FundFlowWritePort.class)
            .id("postgres").to(c -> c.get(PostgresFundFlowStore.class)).primary();
        binder.bind(PostgresConsensusStore.class).to(PostgresConsensusStore.class);
        binder.bind(com.jujin.agent.storage.port.ConsensusPort.class)
            .id("postgres").to(c -> c.get(PostgresConsensusStore.class)).primary();
        binder.bind(com.jujin.agent.storage.port.ConsensusWritePort.class)
            .id("postgres").to(c -> c.get(PostgresConsensusStore.class)).primary();
        binder.bind(PostgresSectorStore.class).to(PostgresSectorStore.class);
        binder.bind(com.jujin.agent.storage.port.SectorPort.class)
            .id("postgres").to(c -> c.get(PostgresSectorStore.class)).primary();
        binder.bind(com.jujin.agent.storage.port.SectorWritePort.class)
            .id("postgres").to(c -> c.get(PostgresSectorStore.class)).primary();
        if (withBffAuth) {
            binder.contribute(HttpFilter.class).addDeferred(CloudAuthFilter.class);
        }
        // 启动即验证 DSN/连接池/迁移：不能等第一条业务请求才发现 URL 缺失。
        binder.contribute(RuntimeHook.class).add("cloud.postgres", new RuntimeHook() {
            @Override public void start(com.jujin.freeway.ioc.Container c) {
                c.get(CloudDatabase.class);
            }
        });

        shared.bind(binder);
    }
}
