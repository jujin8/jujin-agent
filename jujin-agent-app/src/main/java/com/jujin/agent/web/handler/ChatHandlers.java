package com.jujin.agent.web.handler;

import static com.jujin.agent.web.ApiSupport.badRequest;

import com.jujin.agent.data.session.SessionStore;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.agent.web.ApiSupport;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/**
 * Chat相关HTTP端点
 */
public final class ChatHandlers {

    private ChatHandlers() {}

    /**
     * POST /api/chat - 发送消息
     */
    public static final class SendMessage implements RouteHandler {
        private final SessionStore sessions;
        private final com.jujin.agent.data.AccountStore accounts;
        private final com.jujin.agent.harness.loop.TurnRunner turns;
        private final com.jujin.agent.harness.agent.AgentTurn agentTurn;
        private final com.jujin.agent.harness.approval.ApprovalGrants grants;

        public SendMessage(@Inject SessionStore sessions,
                           @Inject com.jujin.agent.data.AccountStore accounts,
                           @Inject com.jujin.agent.harness.loop.TurnRunner turns,
                           @Inject com.jujin.agent.harness.agent.AgentTurn agentTurn,
                           @Inject com.jujin.agent.harness.approval.ApprovalGrants grants) {
            this.accounts = accounts;
            this.sessions = sessions;
            this.turns = turns;
            this.agentTurn = agentTurn;
            this.grants = grants;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpContext ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) {
                throw badRequest("需要 JSON 请求体");
            }
            // 账户即数据分区：会话归属当前账户，不再用 "default" 兜底
            //（旧兜底会让所有未显式传 userId 的调用共享同一个会话域，且掩盖账户缺失）
            String userId = accounts.currentId();
            String message = ApiSupport.strField(body.get("message"), "message");

            if (message == null || message.isBlank()) {
                throw badRequest("缺少 message");
            }

            String sessionId = com.jujin.agent.data.session.Sessions.main();

            // **先写用户消息**：异步路径一直是这么做的；同步路径原来等这一轮跑完才写，
            // 于是流式过程中会话时间线里看不到"用户刚说了什么"，两条路径的事件顺序也不一致。
            var recorder = new com.jujin.agent.data.session.SessionRecorder(sessions, userId, sessionId);
            recorder.message("user", message);

            String response;
            {
                // **能力池路径**：工具的唯一来源是 AbilityCatalog
                var agentResult = new java.util.concurrent.atomic.AtomicReference<
                    com.jujin.agent.harness.agent.AgentTurn.Result>();
                // 进度出口：deep_diagnosis 的节点进度会写进**同一条会话事件流**
                // 客户端声明能处理审批（hitl=true）时，写操作改为 ASK 并读会话授权表；
                // 否则保持全放行 —— 没有审批界面的客户端不该被挂起。
                final com.jujin.agent.harness.agent.AgentTurn turner =
                    Boolean.TRUE.equals(body.get("hitl"))
                        ? agentTurn.withApprovals(com.jujin.agent.runtime.ApprovalPolicy.withGrants(
                            com.jujin.agent.runtime.ApprovalPolicy.confirmWrites(),
                            tool -> grants.isGranted(sessionId, tool)))
                        : agentTurn;
                var agentBody = new com.jujin.agent.harness.loop.TurnRunner.Body<
                        com.jujin.agent.harness.agent.AgentTurn.Result>() {
                    @Override public com.jujin.agent.harness.agent.AgentTurn.Result run(
                            com.jujin.agent.harness.loop.TurnRunner.Context c) throws Exception {
                        return turner.body(accounts.current(), accounts.current().defaultMarket(),
                            message, c.events()).run(c);
                    }
                };
                // 第三个参数：业务失败判定 —— body 正常返回 ≠ 成功（模型失败/触顶都在返回值里）
                var turn = turns.run(userId, sessionId, ctx2 -> {
                    var r = agentBody.run(ctx2);
                    agentResult.set(r);
                    return r;
                }, com.jujin.agent.harness.agent.AgentTurn::awaitingTools,
                    com.jujin.agent.harness.agent.AgentTurn::failureReason);
                if (!turn.ok()) {
                    // 失败要**明确告诉调用方**，不能回 200 + 空文本
                    throw new com.jujin.agent.web.ApiException(502, "这一轮执行失败：" + turn.error());
                }
                var r = agentResult.get();
                response = r == null || r.text() == null ? "" : r.text();
            }

            recorder.message("assistant", response);
            ctx.sendJson(200, Map.of("type", "TEXT", "text", response));
        }
    }

    /**
     * `POST /api/chat/async` —— **提交即返回**，进度走 `GET /api/sessions/{id}/events`。
     *
     * <p>为什么需要它（而 `POST /api/chat` 保留）：同步接口在长任务下会同时失去三样东西 ——
     * 用户看不到进度、代理会超时断开、**没法中断**。TUI 与将来的 Web 都该用它。
     * 同步接口暂时保留给"短任务 + 想要一次性结果"的调用方。
     */
    public static final class SendMessageAsync implements RouteHandler {
        private final SessionStore sessions;
        private final com.jujin.agent.data.AccountStore accounts;
        private final com.jujin.agent.harness.loop.AsyncTurns asyncTurns;

        private final com.jujin.agent.harness.agent.AgentTurn agentTurn;
        private final com.jujin.agent.harness.approval.ApprovalGrants grants;

        @Inject
        public SendMessageAsync(@Inject SessionStore sessions,
                                @Inject com.jujin.agent.data.AccountStore accounts,
                                @Inject com.jujin.agent.harness.loop.AsyncTurns asyncTurns,
                                @Inject com.jujin.agent.harness.agent.AgentTurn agentTurn,
                                @Inject com.jujin.agent.harness.approval.ApprovalGrants grants) {
            this.accounts = accounts;
            this.sessions = sessions;
            this.asyncTurns = asyncTurns;
            this.agentTurn = agentTurn;
            this.grants = grants;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpContext ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) throw badRequest("需要 JSON 请求体");
            String userId = accounts.currentId();
            String message = ApiSupport.strField(body.get("message"), "message");
            if (message == null || message.isBlank()) throw badRequest("缺少 message");

            String sessionId = com.jujin.agent.data.session.Sessions.main();

            // 异步也要写历史 —— 否则"异步问的话"永远不出现在历史里
            var recorder = new com.jujin.agent.data.session.SessionRecorder(sessions, userId, sessionId);
            recorder.message("user", message);

            // 会不会有人回答"要允许吗"，取决于客户端有没有这个界面。
            // body.hitl=true 表示"我这个客户端能处理审批"（TUI 会传），
            // 此时才把写操作改成 ASK；不传则保持全放行 —— 否则没有审批界面的客户端
            // 会看到每轮都停在 AWAITING_USER 然后永远等下去。
            final var effectiveTurn = Boolean.TRUE.equals(body.get("hitl"))
                ? agentTurn.withApprovals(com.jujin.agent.runtime.ApprovalPolicy.withGrants(
                    com.jujin.agent.runtime.ApprovalPolicy.confirmWrites(),
                    tool -> grants.isGranted(sessionId, tool)))
                : agentTurn;

            var accepted = asyncTurns.submit(userId, sessionId, ctx2 -> {
                var r = effectiveTurn.body(accounts.current(),
                    accounts.current().defaultMarket(), message, ctx2.events()).run(ctx2);
                // 失败时不再写一条空的 assistant 消息（那会让历史里出现"模型答了个空"）；
                // turn_state 的 error 字段由 TurnRunner 落盘，客户端据此展示失败。
                var fail = com.jujin.agent.harness.agent.AgentTurn.failureReason(r);
                if (fail == null && r != null && r.text() != null && !r.text().isBlank()) {
                    recorder.message("assistant", r.text());
                }
                return r;
            }, com.jujin.agent.harness.agent.AgentTurn::awaitingTools,
                com.jujin.agent.harness.agent.AgentTurn::failureReason);

            if (!accepted.accepted()) {
                // 忙 ≠ 出错：用 429 让客户端知道"可以重试"，而不是 500
                ctx.sendJson(429, Map.of(
                    "accepted", false, "reason", accepted.reason(), "sessionId", sessionId));
                return;
            }
            ctx.sendJson(202, Map.of(
                "accepted", true,
                "sessionId", sessionId,
                // 客户端据此订阅事件流（含断线重连的 after 语义）
                "eventsPath", "/api/sessions/" + sessionId + "/events"));
        }
    }

    /**
     * GET /api/chat/history - 获取对话历史
     */
    /**
     * `GET /api/chat/history` —— 对话历史。
     *
     * <p><b>历史现在是事件流的投影</b>（`message` 事件），不再是第二套存储。
     * 之前正文存在 `ChatMemory`、事件存在 `SessionStore`，两条时间线一旦不一致就无从判断
     * 「历史里有的、事件流里没有」是谁的问题。合并后只有一个真相。
     */
    public static final class GetHistory implements RouteHandler {
        private final SessionStore sessions;
        private final com.jujin.agent.data.AccountStore accounts;

        @Inject
        public GetHistory(@Inject SessionStore sessions,
                          @Inject com.jujin.agent.data.AccountStore accounts) {
            this.sessions = sessions;
            this.accounts = accounts;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            String userId = accounts.currentId();
            var out = new java.util.ArrayList<Map<String, Object>>();
            for (var meta : sessions.sessions(userId)) {
                var msgs = new java.util.ArrayList<Map<String, Object>>();
                var all = sessions.messages(userId, meta.sessionId());
                // 只回最近 100 条：历史可能很长，分页不在这一版
                int from = Math.max(0, all.size() - 100);
                for (var m : all.subList(from, all.size())) {
                    msgs.add(Map.of("role", m.role(), "content", m.text(),
                        "at", java.time.Instant.ofEpochMilli(m.at()).toString()));
                }
                out.add(Map.of(
                    "sessionId", meta.sessionId(),
                    "updatedAt", meta.updatedAt().toString(),
                    "messageCount", all.size(),
                    "turnState", meta.turnState().name(),
                    "messages", msgs));
            }
            ctx.sendJson(200, Map.of("userId", userId, "sessions", out));
        }
    }

    /**
     * `DELETE /api/chat/session` —— 清理会话。
     *
     * <p><b>改为归档而不是物理删除</b>：事件流是回放与复盘的唯一依据，
     * 删掉就无法解释"当时为什么这么判断"。用户看到的是"这个会话不再出现在列表里"，
     * 效果等同删除；数据留着。
     */
    public static final class ClearSession implements RouteHandler {
        private final SessionStore sessions;
        private final com.jujin.agent.data.AccountStore accounts;

        @Inject
        public ClearSession(@Inject SessionStore sessions,
                            @Inject com.jujin.agent.data.AccountStore accounts) {
            this.sessions = sessions;
            this.accounts = accounts;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            String userId = accounts.currentId();
            String sessionId = ApiSupport.strField(ctx.queryParam("sessionId").orElse(null), "sessionId");
            if (sessionId == null || sessionId.isBlank()) {
                sessionId = com.jujin.agent.data.session.Sessions.main();
            }
            if (!sessions.exists(userId, sessionId)) {
                ctx.sendJson(404, Map.of(
                    "success", false, "reason", "会话不存在：" + sessionId));
                return;
            }
            int count = sessions.messages(userId, sessionId).size();
            sessions.setVisible(userId, sessionId, false);
            ctx.sendJson(200, Map.of(
                "success", true, "archived", true, "sessionId", sessionId, "messageCount", count));
        }
    }

}
