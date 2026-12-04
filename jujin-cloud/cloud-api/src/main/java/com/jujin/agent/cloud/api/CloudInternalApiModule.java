package com.jujin.agent.cloud.api;

import com.jujin.agent.web.LlmRouteRegistry;
import com.jujin.agent.web.handler.AgentBillingHandlers;
import com.jujin.agent.web.handler.AnalysisCnDiagnosisHandlers;
import com.jujin.agent.web.handler.ChatHandlers;
import com.jujin.agent.web.handler.ChatStreamHandlers;
import com.jujin.agent.web.handler.SessionApprovalHandlers;
import com.jujin.agent.web.handler.SessionLifecycleHandlers;
import com.jujin.agent.web.handler.SessionQuestionHandlers;
import com.jujin.agent.web.handler.SessionQueueHandlers;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * cloud 对 BFF 暴露的内部 API 路由面。
 *
 * <p>这里只注册 BFF 真正需要的 {@code /internal/v1/*}；local 的 {@code /api/**}
 * 不属于 cloud 的交付契约，不随 cloud 启动。handler 仍可复用同一套应用服务，
 * 但路由面和 DTO 契约独立演进。
 */
public final class CloudInternalApiModule implements ModuleEx {

    private final LlmRouteRegistry llmRoutes;

    public CloudInternalApiModule(LlmRouteRegistry llmRoutes) {
        this.llmRoutes = llmRoutes;
    }

    @Override
    public void bind(Binder binder) {
        var routes = binder.contribute(Route.class);

        // 非模型依赖：会话、审批、问题、账单。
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

        // 模型依赖：门控必须覆盖 cloud internal 路径，否则未配置 key 时会先执行业务再失败。
        llmRoutes.addLlm(routes,
            Route.post("/internal/v1/chat", ChatHandlers.SendMessage.class),
            Route.post("/internal/v1/chat/stream", ChatStreamHandlers.Stream.class),
            Route.post("/internal/v1/chat/async", ChatHandlers.SendMessageAsync.class),
            Route.get("/internal/v1/diagnose/{code}",
                AnalysisCnDiagnosisHandlers.Diagnose.class),
            Route.get("/internal/v1/diagnose/{code}/stream",
                AnalysisCnDiagnosisHandlers.DiagnoseStream.class));
    }
}
