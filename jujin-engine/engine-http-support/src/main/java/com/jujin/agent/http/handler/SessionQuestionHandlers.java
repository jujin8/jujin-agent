package com.jujin.agent.http.handler;

import static com.jujin.agent.http.support.ApiSupport.badRequest;
import static com.jujin.agent.http.support.ApiSupport.pathVar;
import static com.jujin.agent.http.support.ApiSupport.queryParam;

import com.jujin.agent.session.SessionStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;


/**
 * 独立问题：列表、回答、撤回（问题/回答都从事件流折叠）。
 *
 * <p>从原 {@code SessionHandlers}（832 行）按职责拆出；路由与 DI 构造不变，
 * 只按会话生命周期/队列/审批/问题分组，降低单文件 review 与变更放大。
 */
public final class SessionQuestionHandlers {

    private SessionQuestionHandlers() {}

    /**
     * `GET /api/sessions/{id}/questions?status=pending` —— 独立于 turn 的问题列表。
     *
     * <p>问题/回答都从会话事件流折叠，不另存一份状态；刷新页面或断线重连后仍能看到。
     */
    public static final class ListQuestions implements RouteHandler {
        private final com.jujin.agent.harness.question.PendingQuestions questions;
        private final SessionStorePort store;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        @Inject
        public ListQuestions(com.jujin.agent.harness.question.PendingQuestions questions,
                             SessionStorePort store,
                             com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.questions = questions;
            this.store = store;
            this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");
            String raw = queryParam(ctx, "status");
            com.jujin.agent.harness.question.PendingQuestions.Status filter = null;
            if (raw != null && !raw.isBlank()) {
                try {
                    filter = com.jujin.agent.harness.question.PendingQuestions.Status
                        .valueOf(raw.strip().toUpperCase(java.util.Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    throw badRequest("status 只支持 pending/answered/withdrawn");
                }
            }
            String accountId = requestAccounts.require().accountId();
            if (!store.exists(accountId, sessionId)) {
                ctx.sendJson(404, Map.of(
                    "error", "会话不存在：" + sessionId,
                    "code", "SESSION_NOT_FOUND"));
                return;
            }
            var list = questions.list(accountId, sessionId, filter).stream()
                .map(com.jujin.agent.harness.question.PendingQuestions.Question::toMap)
                .toList();
            ctx.sendJson(200, Map.of(
                "sessionId", sessionId,
                "questions", list));
        }
    }

    /** `POST /api/sessions/{id}/questions/{questionId}/answer` —— 记录回答。 */
    public static final class AnswerQuestion implements RouteHandler {
        private final com.jujin.agent.harness.question.PendingQuestions questions;
        private final SessionStorePort store;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        private final com.jujin.agent.harness.loop.TurnFactory turns;

        @Inject
        public AnswerQuestion(com.jujin.agent.harness.question.PendingQuestions questions,
                              SessionStorePort store,
                              com.jujin.agent.http.support.RequestAccounts requestAccounts,
                              com.jujin.agent.harness.loop.TurnFactory turns) {
            this.questions = questions;
            this.store = store;
            this.requestAccounts = requestAccounts;
            this.turns = turns;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            String questionId = pathVar(ctx, "questionId");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");
            if (questionId == null || questionId.isBlank()) throw badRequest("缺少 questionId");
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) throw badRequest("需要 JSON 请求体");
            String answer = com.jujin.agent.http.support.ApiSupport.strField(
                body.get("answer"), "answer");
            if (answer == null || answer.isBlank()) throw badRequest("缺少 answer");

            var account = requestAccounts.require();
            String accountId = account.accountId();
            if (!store.exists(accountId, sessionId)) {
                ctx.sendJson(404, Map.of(
                    "error", "会话不存在：" + sessionId, "code", "SESSION_NOT_FOUND"));
                return;
            }
            var change = questions.answer(accountId, sessionId, questionId, answer);
            switch (change.outcome()) {
                case NOT_FOUND -> {
                    ctx.sendJson(404, Map.of(
                        "error", "问题不存在：" + questionId, "code", "QUESTION_NOT_FOUND"));
                    return;
                }
                case NOT_PENDING -> {
                    ctx.sendJson(409, Map.of(
                        "error", "问题已撤回，不能再回答", "code", "QUESTION_NOT_PENDING"));
                    return;
                }
                case CONFLICT -> {
                    ctx.sendJson(409, Map.of(
                        "error", "问题已经回答过，不能覆盖", "code", "QUESTION_CONFLICT"));
                    return;
                }
                default -> { }
            }

            boolean continueTurn = Boolean.TRUE.equals(body.get("continue"));
            var out = new LinkedHashMap<String, Object>();
            out.put("sessionId", sessionId);
            out.put("question", change.question().toMap());
            out.put("continued", false);
            if (continueTurn) {
                // 回答已落事件与 user 消息；这里只显式再启动一轮“继续”，不重放原 prompt。
                var accepted = turns.submitInteractive(account, sessionId,
                    "继续处理上面的回答。", false);
                out.put("continued", accepted.accepted());
                if (!accepted.accepted()) {
                    out.put("continuationError", accepted.reason());
                } else if (accepted.reason() != null) {
                    out.put("continuationQueued", accepted.reason());
                }
            }
            ctx.sendJson(200, out);
        }
    }

    /** `POST /api/sessions/{id}/questions/{questionId}/withdraw` —— 撤回待答问题。 */
    public static final class WithdrawQuestion implements RouteHandler {
        private final com.jujin.agent.harness.question.PendingQuestions questions;
        private final SessionStorePort store;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        @Inject
        public WithdrawQuestion(com.jujin.agent.harness.question.PendingQuestions questions,
                                SessionStorePort store,
                                com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.questions = questions;
            this.store = store;
            this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            String questionId = pathVar(ctx, "questionId");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");
            if (questionId == null || questionId.isBlank()) throw badRequest("缺少 questionId");
            String accountId = requestAccounts.require().accountId();
            if (!store.exists(accountId, sessionId)) {
                ctx.sendJson(404, Map.of(
                    "error", "会话不存在：" + sessionId, "code", "SESSION_NOT_FOUND"));
                return;
            }
            var change = questions.withdraw(accountId, sessionId, questionId);
            switch (change.outcome()) {
                case NOT_FOUND -> {
                    ctx.sendJson(404, Map.of(
                        "error", "问题不存在：" + questionId, "code", "QUESTION_NOT_FOUND"));
                    return;
                }
                case CONFLICT -> {
                    ctx.sendJson(409, Map.of(
                        "error", "问题已经回答，不能撤回", "code", "QUESTION_ALREADY_ANSWERED"));
                    return;
                }
                default -> { }
            }
            ctx.sendJson(200, Map.of(
                "sessionId", sessionId,
                "question", change.question().toMap()));
        }
    }
}
