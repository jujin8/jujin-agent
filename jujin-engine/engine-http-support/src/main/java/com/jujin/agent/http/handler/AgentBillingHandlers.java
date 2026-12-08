package com.jujin.agent.http.handler;

import com.jujin.agent.session.SessionStorePort;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/**
 * Agent 侧账单对账入口 —— BFF 在 SSE 提前断开时按 turnId 拉取。
 *
 * <p>账单不依赖 SSE 连接：Turn 完成时无论客户端是否还在，都会写
 * {@code turn_bill} 会话事件；这里只读事件流，不参与执行。
 */
public final class AgentBillingHandlers {

    private AgentBillingHandlers() { }

    /** {@code GET /internal/v1/billing/turns/{sessionId}/{turnId}}。 */
    public static final class TurnBill implements RouteHandler {
        private final SessionStorePort sessions;
        private final RequestAccounts accounts;

        @Inject
        public TurnBill(SessionStorePort sessions, RequestAccounts accounts) {
            this.sessions = sessions;
            this.accounts = accounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = ctx.pathVar("sessionId").orElse("");
            String turnId = ctx.pathVar("turnId").orElse("");
            if (sessionId.isBlank() || turnId.isBlank()) {
                ctx.sendJson(400, Map.of("error", "缺少 sessionId/turnId",
                    "code", "INVALID_REQUEST"));
                return;
            }
            String accountId = accounts.id();
            if (!sessions.exists(accountId, sessionId)) {
                ctx.sendJson(404, Map.of("error", "会话不存在", "code", "SESSION_NOT_FOUND"));
                return;
            }
            var events = sessions.events(accountId, sessionId);
            for (int i = events.size() - 1; i >= 0; i--) {
                var event = events.get(i);
                if (!"turn_bill".equals(event.type())) continue;
                if (turnId.equals(String.valueOf(event.data().get("turnId")))) {
                    ctx.sendJson(200, event.data());
                    return;
                }
            }
            ctx.sendJson(404, Map.of("error", "账单尚未落盘", "code", "BILL_NOT_FOUND",
                "turnId", turnId));
        }
    }
}
