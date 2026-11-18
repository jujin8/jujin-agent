package com.jujin.agent.cloud;

import com.jujin.agent.account.AccountDirectoryPort;
import com.jujin.agent.account.WatchlistPort;
import com.jujin.agent.abilities.portfolio.PortfolioPort;
import com.jujin.agent.abilities.portfolio.PortfolioService;
import com.jujin.agent.storage.memory.AgentMemoryPort;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import com.jujin.agent.abilities.support.profile.UserProfilePort;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.agent.scheduler.ScheduleStorePort;
import com.jujin.agent.scheduler.SchedulerJobPort;
import com.jujin.agent.scheduler.SchedulerLeasePort;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.effects.ApprovalGrantStore;
import com.jujin.agent.harness.loop.TurnLeaseStore;
import com.jujin.agent.harness.loop.AsyncRunningStore;
import com.jujin.agent.harness.loop.AsyncSlotStore;
import com.jujin.agent.harness.loop.AsyncTurns;
import com.jujin.agent.harness.loop.TurnQueue;
import com.jujin.agent.harness.loop.SteerMailbox;
import com.jujin.agent.assess.store.DiagnosisStorePort;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.ledger.AttributionStorePort;
import com.jujin.agent.storage.db.AccountDatabasePort;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.PostgresMemoryRepository;
import com.jujin.agent.cloud.store.PostgresPortfolioRepository;
import com.jujin.agent.cloud.store.PostgresAccountDatabases;
import com.jujin.agent.cloud.store.PostgresApprovalGrantStore;
import com.jujin.agent.cloud.store.PostgresAsyncRunningStore;
import com.jujin.agent.cloud.store.PostgresAsyncSlotStore;
import com.jujin.agent.cloud.store.PostgresAccountDirectory;
import com.jujin.agent.cloud.store.PostgresSessionStore;
import com.jujin.agent.cloud.store.PostgresSteerMailboxBackend;
import com.jujin.agent.cloud.store.PostgresTurnLeaseStore;
import com.jujin.agent.cloud.store.PostgresTurnQueueBackend;
import com.jujin.agent.cloud.store.PostgresDiagnosisStore;
import com.jujin.agent.cloud.store.PostgresScheduleStore;
import com.jujin.agent.cloud.store.PostgresSchedulerJobs;
import com.jujin.agent.cloud.store.PostgresSchedulerLease;
import com.jujin.agent.cloud.store.PostgresRunStore;
import com.jujin.agent.cloud.store.PostgresJobStore;
import com.jujin.agent.cloud.store.PostgresUserProfileStore;
import com.jujin.agent.cloud.store.PostgresWatchlistStore;
import com.jujin.agent.app.SharedAppModule;
import com.jujin.agent.web.handler.AnalysisCnDiagnosisHandlers;
import com.jujin.agent.web.handler.AgentBillingHandlers;
import com.jujin.agent.web.handler.ChatHandlers;
import com.jujin.agent.web.handler.ChatStreamHandlers;
import com.jujin.agent.web.handler.SessionApprovalHandlers;
import com.jujin.agent.web.handler.SessionLifecycleHandlers;
import com.jujin.agent.web.handler.SessionQuestionHandlers;
import com.jujin.agent.web.handler.SessionQueueHandlers;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;

/**
 * cloud profile 的模块装配 —— 与 local 共用业务/HTTP 装配，但**不注册 local 过滤器**。
 *
 * <ul>
 *   <li>身份入口：{@link CloudAuthFilter}（内部 JWT → RequestContext）；</li>
 *   <li>账户目录：{@link CloudAccountDirectory}（只认 JWT 里的账户，不读本地文件）；</li>
 *   <li>内部路由：{@code /internal/v1/*} 是 BFF 的入口别名；复用的 handler 与 local 完全同一套，
 *       避免出现“云端专用业务实现”第二条管线。</li>
 * </ul>
 *
 * <p>cloud 入口仍包含 {@code DataModule}/{@code SessionModule} 的本地具体绑定（行情、账户元数据、
 * 调度等），但账户私有状态端口已用 Postgres 实现覆盖：Watchlist/Portfolio/Memory/Session/
 * DiagnosisStore/DiagnosisMemory/Alert/NodeDetail。
 * 其余仍走本地实现的端口/具体类，后续按同一方式替换。
 */
public final class AgentCloudModule implements ModuleEx {

    private final SharedAppModule shared = new SharedAppModule();

    @Override
    public void bind(Binder binder) {
        binder.bind(AccountDirectoryPort.class).id("postgres")
            .to(PostgresAccountDirectory.class).primary();
        binder.bind(AccountDatabasePort.class).id("postgres")
            .to(PostgresAccountDatabases.class).primary();
        binder.bind(AttributionStore.class).id("postgres")
            .to(c -> new AttributionStore(c.get(AccountDatabasePort.class)))
            .primary();
        binder.bind(AttributionStorePort.class).id("postgres")
            .to(c -> c.get(AttributionStore.class)).primary();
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
        binder.bind(PortfolioPort.class).id("postgres")
            .to(c -> new PortfolioService(new PostgresPortfolioRepository(c.get(CloudDatabase.class))))
            .primary();
        binder.bind(AgentMemoryPort.class).id("postgres")
            .to(c -> new AgentMemoryStore(new PostgresMemoryRepository(c.get(CloudDatabase.class))))
            .primary();
        binder.bind(PostgresSessionStore.class).to(PostgresSessionStore.class);
        binder.bind(SessionStorePort.class).id("postgres")
            .to(c -> c.get(PostgresSessionStore.class)).primary();
        binder.contribute(RuntimeHook.class).addDeferred(CloudSessionArchiver.class);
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
        binder.bind(JobStore.class).id("postgres")
            .to(PostgresJobStore.class).primary();
        binder.bind(DiagnosisStorePort.class).id("postgres")
            .to(c -> new PostgresDiagnosisStore(c.get(CloudDatabase.class),
                c.get(AttributionStorePort.class), c.get(java.time.Clock.class)))
            .primary();
        binder.bind(com.jujin.agent.assess.store.NodeDetailStore.class).id("postgres")
            .to(com.jujin.agent.cloud.store.PostgresNodeDetailStore.class).primary();
        binder.bind(com.jujin.agent.assess.store.DiagnosisMemoryStore.class).id("postgres")
            .to(com.jujin.agent.cloud.store.PostgresDiagnosisMemoryStore.class).primary();
        binder.bind(com.jujin.agent.account.AlertStorePort.class).id("postgres")
            .to(com.jujin.agent.cloud.store.PostgresAlertStore.class).primary();
        binder.bind(com.jujin.agent.storage.object.ObjectStoragePort.class).id("postgres")
            .to(com.jujin.agent.cloud.store.PostgresObjectStorage.class).primary();
        binder.contribute(HttpFilter.class).addDeferred(CloudAuthFilter.class);
        // 启动即验证 DSN/连接池/迁移：不能等第一条业务请求才发现 URL 缺失。
        binder.contribute(RuntimeHook.class).add("cloud.postgres", new RuntimeHook() {
            @Override public void start(com.jujin.freeway.ioc.Container c) {
                c.get(CloudDatabase.class);
            }
        });

        var routes = binder.contribute(Route.class);
        routes.add(Route.post("/internal/v1/chat", ChatHandlers.SendMessage.class));
        routes.add(Route.post("/internal/v1/chat/stream", ChatStreamHandlers.Stream.class));
        routes.add(Route.post("/internal/v1/chat/async", ChatHandlers.SendMessageAsync.class));
        routes.add(Route.post("/internal/v1/chat/session/restore",
            ChatHandlers.RestoreSession.class));
        routes.add(Route.delete("/internal/v1/chat/session/permanent",
            ChatHandlers.PermanentDeleteSession.class));
        routes.add(Route.get("/internal/v1/sessions", SessionLifecycleHandlers.ListSessions.class));
        routes.add(Route.get("/internal/v1/billing/turns/{sessionId}/{turnId}",
            AgentBillingHandlers.TurnBill.class));
        routes.add(Route.get("/internal/v1/sessions/{id}/events", SessionLifecycleHandlers.Events.class));
        routes.add(Route.post("/internal/v1/sessions/{id}/interrupt", SessionQueueHandlers.Interrupt.class));
        routes.add(Route.post("/internal/v1/sessions/{id}/continue", SessionQueueHandlers.ContinueQueue.class));
        routes.add(Route.post("/internal/v1/sessions/{id}/steer", SessionQueueHandlers.Steer.class));
        routes.add(Route.post("/internal/v1/sessions/{id}/approvals", SessionApprovalHandlers.Approvals.class));
        routes.add(Route.get("/internal/v1/sessions/{id}/approvals/pending",
            SessionApprovalHandlers.PendingApprovalList.class));
        routes.add(Route.post("/internal/v1/sessions/{id}/approvals/{approvalId}/decide",
            SessionApprovalHandlers.DecideApproval.class));
        routes.add(Route.get("/internal/v1/sessions/{id}/questions",
            SessionQuestionHandlers.ListQuestions.class));
        routes.add(Route.post("/internal/v1/sessions/{id}/questions/{questionId}/answer",
            SessionQuestionHandlers.AnswerQuestion.class));
        routes.add(Route.post("/internal/v1/sessions/{id}/questions/{questionId}/withdraw",
            SessionQuestionHandlers.WithdrawQuestion.class));
        routes.add(Route.get("/internal/v1/diagnose/{code}",
            AnalysisCnDiagnosisHandlers.Diagnose.class));
        routes.add(Route.get("/internal/v1/diagnose/{code}/stream",
            AnalysisCnDiagnosisHandlers.DiagnoseStream.class));

        shared.bind(binder);
    }
}
