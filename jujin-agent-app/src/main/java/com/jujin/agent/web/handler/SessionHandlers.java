package com.jujin.agent.web.handler;

import static com.jujin.agent.web.support.ApiSupport.badRequest;
import static com.jujin.agent.web.support.ApiSupport.pathVar;
import static com.jujin.agent.web.support.ApiSupport.queryParam;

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
 * 会话相关路由 —— 事件流（SSE）与三态查询。
 *
 * <p><b>事件流为什么要带 {@code after}</b>：客户端断线重连时用它告诉服务端"我已经收到哪里"。
 * 配合 SSE 帧的 {@code id}（就是 seq），前端不需要自己维护第二套游标。
 *
 * <p><b>为什么这里不做鉴权</b>：jujin 是**本地应用**（环回监听 + 单用户多账户），
 * 账户切换是数据分区而不是身份。加一层 token 只会让本地使用变麻烦而不增加安全性。
 * 这一点写在这里，是因为将来若真做远程访问，这里就是必须改的第一处。
 */
public final class SessionHandlers {

    private SessionHandlers() {}

    /**
     * `GET /api/sessions/{id}/events?after=N` —— 会话事件流（SSE）。
     *
     * <p>先回放 {@code after} 之后的历史，再接直播；客户端拿到的每帧 {@code id} 都是 seq。
     */
    public static final class Events implements RouteHandler {
        private final SessionStorePort store;
        private final SessionHub hub;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;

        @Inject
        public Events(SessionStorePort store, SessionHub hub,
                      com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            this.store = store;
            this.hub = hub;
            this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");

            long after = 0;
            String afterRaw = queryParam(ctx, "after");
            if (afterRaw != null && !afterRaw.isBlank()) {
                try {
                    after = Long.parseLong(afterRaw.trim());
                } catch (NumberFormatException e) {
                    throw badRequest("after 必须是整数（收到的最大 seq）：" + afterRaw);
                }
            }

            String accountId = requestAccounts.id();
            if (!store.exists(accountId, sessionId)) {
                // 会话不存在时**不假装空流**：前端据此提示"会话不存在"而不是"没有进度"
                throw badRequest("会话不存在：" + sessionId);
            }

            try (SseEmitter emitter = ctx.sse()) {
                emitter.pipe(hub.stream(accountId, sessionId, after));
            }
        }
    }

    /**
     * `GET /api/sessions/{id}/status` —— 只读状态快照。
     *
     * <p>把 running / HITL 待审批 / 待答问题 / 队列 / 插话邮箱 / canAccept 放到一个响应里，
     * 客户端不必分别轮询六条接口再自己合并。
     */
    public static final class Status implements RouteHandler {
        private final SessionStorePort store;
        private final com.jujin.agent.harness.loop.SessionStatusService status;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;

        @Inject
        public Status(SessionStorePort store,
                      com.jujin.agent.harness.loop.SessionStatusService status,
                      com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            this.store = store;
            this.status = status;
            this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");
            String accountId = requestAccounts.require().accountId();
            if (!store.exists(accountId, sessionId)) {
                ctx.sendJson(404, Map.of(
                    "error", "会话不存在：" + sessionId,
                    "code", "SESSION_NOT_FOUND"));
                return;
            }
            ctx.sendJson(200, status.status(accountId, sessionId));
        }
    }

    /**
     * `POST /api/sessions/{id}/rewind` —— 消息级回退。
     *
     * <p>只追加一条 {@code message_rewind} 标记，截断后续对话上下文；**不删除事件、
     * 不回滚工具副作用、不撤销报告/记忆/账本/账单**。历史 API、模型上下文与工具台账
     * 读取时按标记投影。
     */
    public static final class Rewind implements RouteHandler {
        private final SessionStorePort store;
        private final com.jujin.agent.harness.loop.SessionStatusService status;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;
        private final SessionHub hub;
        private final com.jujin.agent.harness.loop.TurnLeaseStore leases;
        /** rewind 的租约代数仅需唯一；与 TurnRunner 的代数不需要共用。 */
        private static final java.util.concurrent.atomic.AtomicLong REWIND_GENERATION =
            new java.util.concurrent.atomic.AtomicLong();

        @Inject
        public Rewind(SessionStorePort store,
                      com.jujin.agent.harness.loop.SessionStatusService status,
                      com.jujin.agent.web.support.RequestAccounts requestAccounts,
                      SessionHub hub,
                      com.jujin.agent.harness.loop.TurnLeaseStore leases) {
            this.store = store;
            this.status = status;
            this.requestAccounts = requestAccounts;
            this.hub = hub;
            this.leases = leases;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) throw badRequest("需要 JSON 请求体");
            String throughTurnId = com.jujin.agent.web.support.ApiSupport.strField(
                body.get("throughTurnId"), "throughTurnId");
            if (throughTurnId == null || throughTurnId.isBlank()) {
                throw badRequest("缺少 throughTurnId");
            }

            var account = requestAccounts.require();
            String accountId = account.accountId();
            if (!store.exists(accountId, sessionId)) {
                ctx.sendJson(404, Map.of(
                    "error", "会话不存在：" + sessionId, "code", "SESSION_NOT_FOUND"));
                return;
            }

            var pre = status.status(accountId, sessionId);
            String preBlocked = rewindBlocked(pre);
            if (preBlocked != null) {
                ctx.sendJson(409, Map.of(
                    "error", "当前会话不能回退：" + preBlocked,
                    "code", blockedCode(pre),
                    "status", pre));
                return;
            }

            // 与 TurnRunner 用同一把会话租约：回退检查 + 标记追加期间，任何新轮次
            // 都抢不到会话闸，不会出现“刚检查完 IDLE，下一轮就开始写”的窗口。
            var key = com.jujin.agent.runtime.session.SessionKey.of(accountId, sessionId);
            long generation = REWIND_GENERATION.incrementAndGet();
            if (!leases.tryStart(key, generation)) {
                ctx.sendJson(409, Map.of(
                    "error", "会话已被另一轮占用，请稍后重试",
                    "code", "SESSION_RUNNING"));
                return;
            }
            try {
                // 拿租约后重新看审批/问题/队列（running 会因本次租约而变成 true，故忽略）。
                var snapshot = status.status(accountId, sessionId);
                String blocked = rewindBlockedWithoutRunning(snapshot);
                if (blocked != null) {
                    ctx.sendJson(409, Map.of(
                        "error", "当前会话不能回退：" + blocked,
                        "code", blockedCodeWithoutRunning(snapshot),
                        "status", snapshot));
                    return;
                }

                var visible = store.visibleEvents(accountId, sessionId);
                var target = com.jujin.agent.session.SessionRewind.findTarget(visible, throughTurnId);
                if (target.isEmpty()) {
                    ctx.sendJson(400, Map.of(
                        "error", "目标不是可回退的已完成 assistant 轮：" + throughTurnId,
                        "code", "NOT_A_REWIND_ANCHOR"));
                    return;
                }
                var t = target.get();
                String reason = com.jujin.agent.web.support.ApiSupport.strField(
                    body.get("reason"), "reason");
                if (reason == null) reason = "";
                if (reason.length() > 500) reason = reason.substring(0, 500);

                var data = new LinkedHashMap<String, Object>();
                data.put("throughTurnId", t.turnId());
                data.put("cutSeq", t.cutSeq());
                data.put("hiddenTurns", t.hiddenTurns());
                data.put("reason", reason);
                var recorder = new com.jujin.agent.session.SessionRecorder(
                    store, accountId, sessionId, e -> hub.publish(accountId, sessionId, e));
                recorder.progress(com.jujin.agent.runtime.event.SessionEventType
                    .MESSAGE_REWIND.type(), data);

                ctx.sendJson(200, Map.of(
                    "rewound", true,
                    "sessionId", sessionId,
                    "throughTurnId", t.turnId(),
                    "cutSeq", t.cutSeq(),
                    "hiddenTurns", t.hiddenTurns(),
                    "note", "只回退对话上下文；报告、记忆、自选、账本、账单和已执行工具副作用不会撤销"));
            } finally {
                leases.finish(key, generation);
            }
        }

        private static String rewindBlocked(Map<String, Object> s) {
            if (Boolean.TRUE.equals(s.get("running"))) return "会话仍在运行";
            if (Boolean.TRUE.equals(s.get("awaitingApproval"))) return "还有待审批工具";
            if (Boolean.TRUE.equals(s.get("awaitingQuestion"))) return "还有未回答的独立问题";
            if (num(s.get("queued")) > 0 || num(s.get("inflight")) > 0) return "还有排队输入";
            if (num(s.get("steerPending")) > 0) return "还有待生效的插话";
            if ("AWAITING_USER".equals(String.valueOf(s.get("turnState")))) return "会话正在等待用户";
            return null;
        }

        private static String rewindBlockedWithoutRunning(Map<String, Object> s) {
            if (Boolean.TRUE.equals(s.get("awaitingApproval"))) return "还有待审批工具";
            if (Boolean.TRUE.equals(s.get("awaitingQuestion"))) return "还有未回答的独立问题";
            if (num(s.get("queued")) > 0 || num(s.get("inflight")) > 0) return "还有排队输入";
            if (num(s.get("steerPending")) > 0) return "还有待生效的插话";
            if ("AWAITING_USER".equals(String.valueOf(s.get("turnState")))) return "会话正在等待用户";
            return null;
        }

        private static String blockedCodeWithoutRunning(Map<String, Object> s) {
            if (Boolean.TRUE.equals(s.get("awaitingApproval"))) return "APPROVAL_PENDING";
            if (Boolean.TRUE.equals(s.get("awaitingQuestion"))) return "QUESTION_PENDING";
            if (num(s.get("queued")) > 0 || num(s.get("inflight")) > 0) return "SESSION_QUEUED";
            if (num(s.get("steerPending")) > 0) return "STEER_PENDING";
            return "SESSION_AWAITING_USER";
        }

        private static String blockedCode(Map<String, Object> s) {
            if (Boolean.TRUE.equals(s.get("running"))) return "SESSION_RUNNING";
            if (Boolean.TRUE.equals(s.get("awaitingApproval"))) return "APPROVAL_PENDING";
            if (Boolean.TRUE.equals(s.get("awaitingQuestion"))) return "QUESTION_PENDING";
            if (num(s.get("queued")) > 0 || num(s.get("inflight")) > 0) return "SESSION_QUEUED";
            if (num(s.get("steerPending")) > 0) return "STEER_PENDING";
            return "SESSION_AWAITING_USER";
        }

        private static long num(Object value) {
            if (value instanceof Number n) return n.longValue();
            try {
                return value == null ? 0 : Long.parseLong(String.valueOf(value));
            } catch (NumberFormatException e) {
                return 0;
            }
        }
    }

    /**
     * `POST /api/sessions/{id}/interrupt` —— 中止该会话当前这一轮。
     *
     * <p>语义是"请求中止"，不是"立即杀掉"：正在执行的工具要自己轮询取消标记。
     * 所以返回 202 + `requested:true`，真实结束由事件流里的 `turn_state → IDLE` 体现。
     */
    public static final class Interrupt implements RouteHandler {
        private final com.jujin.agent.harness.loop.TurnFactory turns;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;

        @Inject
        public Interrupt(com.jujin.agent.harness.loop.TurnFactory turns,
                         com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            this.turns = turns;
            this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");
            // 停止 = 中止这一轮 + **暂停队列**（排队的消息不丢，但不自动续跑）
            boolean running = turns.interrupt(requestAccounts.id(), sessionId);
            ctx.sendJson(202, Map.of(
                "sessionId", sessionId,
                "requested", true,
                // 说清"当时有没有在跑"：没在跑时中止无意义，客户端不该等
                "wasRunning", running,
                "queuePaused", true));
        }
    }

    /**
     * `POST /api/sessions/{id}/continue` —— **显式继续发送**（解除 Stop 造成的队列暂停）。
     *
     * <p>为什么需要单独一条：Stop 之后队列是暂停的，而"再发一条消息"不应该静默把
     * 用户按下的停止撤销掉。继续必须是一个明确动作，否则"我停了它怎么又跑起来了"。
     */
    public static final class ContinueQueue implements RouteHandler {
        private final com.jujin.agent.harness.loop.TurnFactory turns;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;

        @Inject
        public ContinueQueue(com.jujin.agent.harness.loop.TurnFactory turns,
                             @Inject com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            this.turns = turns;
            this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");
            int queued = turns.resumeQueue(requestAccounts.require(), sessionId, false);
            ctx.sendJson(202, Map.of(
                "sessionId", sessionId,
                "resumed", true,
                "queued", queued));
        }
    }

    /**
     * `POST /api/sessions/{id}/steer` —— **运行中补充一句**。
     *
     * <p>body：{@code {"message":"另外把 2021 年也带上"}}。
     *
     * <p>三种归宿用 {@code mode} 表达，客户端不需要赌"这一轮是不是刚好结束了"：
     * <ul>
     *   <li>{@code steered} —— 已进本轮邮箱，下一次模型调用前生效；</li>
     *   <li>{@code queued} —— 本轮已在收尾或邮箱已满，转成排队（带位置）；</li>
     *   <li>{@code turn} —— 会话其实空闲，这句当成新的一轮跑。</li>
     * </ul>
     * 只有"连排队都进不去"才回 429 —— 那是真的没送达，必须让用户知道。
     */
    public static final class Steer implements RouteHandler {
        private final com.jujin.agent.harness.loop.TurnFactory turns;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;

        @Inject
        public Steer(com.jujin.agent.harness.loop.TurnFactory turns,
                     com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            this.turns = turns;
            this.requestAccounts = requestAccounts;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) throw badRequest("需要 JSON 请求体");
            String message = com.jujin.agent.web.support.ApiSupport.strField(body.get("message"), "message");
            if (message == null || message.isBlank()) throw badRequest("缺少 message");

            com.jujin.agent.harness.loop.TurnFactory.SteerReceipt receipt;
            try {
                receipt = turns.steer(requestAccounts.require(), sessionId, message,
                    Boolean.TRUE.equals(body.get("hitl")));
            } catch (RuntimeException e) {
                // 服务端异常发生在“可能已写入/可能没写入”的边界上：不能报成普通 500。
                // UNKNOWN 的语义是“结果不可确认”，客户端必须查会话状态，不能自动重发。
                ctx.sendJson(503, Map.of(
                    "sessionId", sessionId,
                    "mode", "unknown",
                    "reason", "ADMISSION_UNKNOWN",
                    "retryable", false,
                    "error", "补充投递结果不可确认，请先查看会话事件，不要自动重发"));
                return;
            }

            var out = new LinkedHashMap<String, Object>();
            out.put("sessionId", sessionId);
            switch (receipt.mode()) {
                case STEERED -> {
                    out.put("mode", "steered");
                    out.put("steerId", receipt.steerId());
                    out.put("retryable", false);
                    ctx.sendJson(200, out);
                }
                case QUEUED -> {
                    out.put("mode", "queued");
                    out.put("position", receipt.position());
                    out.put("reason", receipt.reason());
                    out.put("retryable", false);
                    ctx.sendJson(200, out);
                }
                case STARTED -> {
                    // 线上保留 mode=turn（既有客户端契约），内部语义是 STARTED。
                    out.put("mode", "turn");
                    out.put("retryable", false);
                    ctx.sendJson(202, out);
                }
                case UNKNOWN -> {
                    out.put("mode", "unknown");
                    out.put("reason", receipt.reason());
                    out.put("retryable", false);
                    out.put("error", "补充投递结果不可确认，请先查看会话事件，不要自动重发");
                    ctx.sendJson(503, out);
                }
                default -> {
                    // 400 vs 429 要分清：能把内容改好后重发的是 400，
                    // "现在没容量、等会再来"才是 429。混用会让客户端重试策略选错。
                    boolean capacity = receipt.retryable();
                    out.put("error", switch (String.valueOf(receipt.reason())) {
                        case "TOO_LONG" -> "补充太长（上限 " + com.jujin.agent.harness.loop
                            .SteerMailbox.MAX_TEXT_CHARS + " 字符），请缩短后再发";
                        case "EMPTY" -> "缺少 message";
                        default -> capacity
                            ? "补充没送达（排队已满）—— 稍后可重试"
                            : "补充没送达 —— 请重新发送";
                    });
                    out.put("reason", receipt.reason());
                    out.put("retryable", receipt.retryable());
                    ctx.sendJson(capacity ? 429 : 400, out);
                }
            }
        }
    }

    /** `GET /api/sessions/{id}/approvals/pending` —— HITL 待审批批次。 */
    public static final class PendingApprovalList implements RouteHandler {
        private final com.jujin.agent.harness.approval.PendingApprovals approvals;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;

        @Inject
        public PendingApprovalList(com.jujin.agent.harness.approval.PendingApprovals approvals,
                                   com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            this.approvals = approvals;
            this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");
            var account = requestAccounts.require();
            var pending = approvals.pending(account.accountId(), sessionId);
            if (pending.isEmpty()) {
                ctx.sendJson(200, Map.of("sessionId", sessionId, "pending", false));
                return;
            }
            ctx.sendJson(200, Map.of(
                "sessionId", sessionId,
                "pending", true,
                "approval", pending.get().toMap()));
        }
    }

    /**
     * `POST /api/sessions/{id}/approvals/{approvalId}/decide` —— 一次 tool call 的 HITL 决策。
     *
     * <p>整批 ASK 都决策后才 resume；只执行用户批准的原 tool call，不重跑原 user prompt。
     */
    public static final class DecideApproval implements RouteHandler {
        private final com.jujin.agent.harness.approval.PendingApprovals approvals;
        private final com.jujin.agent.harness.loop.TurnFactory turns;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;

        @Inject
        public DecideApproval(com.jujin.agent.harness.approval.PendingApprovals approvals,
                              com.jujin.agent.harness.loop.TurnFactory turns,
                              com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            this.approvals = approvals;
            this.turns = turns;
            this.requestAccounts = requestAccounts;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            String approvalId = pathVar(ctx, "approvalId");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");
            if (approvalId == null || approvalId.isBlank()) throw badRequest("缺少 approvalId");
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) throw badRequest("需要 JSON 请求体");
            String callId = com.jujin.agent.web.support.ApiSupport.strField(
                body.get("callId"), "callId");
            if (callId == null || callId.isBlank()) throw badRequest("缺少 callId");
            Object rawGranted = body.get("granted");
            if (!(rawGranted instanceof Boolean granted)) throw badRequest("granted 必须是 boolean");

            var account = requestAccounts.require();
            var change = approvals.decide(account.accountId(), sessionId, approvalId, callId, granted);
            switch (change.outcome()) {
                case NOT_FOUND -> {
                    ctx.sendJson(404, Map.of(
                        "error", "待审批批次或调用不存在", "code", "APPROVAL_NOT_FOUND"));
                    return;
                }
                case CONFLICT -> {
                    ctx.sendJson(409, Map.of(
                        "error", "该调用已有不同决策", "code", "APPROVAL_CONFLICT"));
                    return;
                }
                case EXPIRED -> {
                    ctx.sendJson(409, Map.of(
                        "error", "审批已过期，请重新发起工具调用", "code", "APPROVAL_EXPIRED"));
                    return;
                }
                default -> { }
            }
            var snapshot = change.snapshot();
            if (!snapshot.allDecided()) {
                ctx.sendJson(200, Map.of(
                    "sessionId", sessionId,
                    "resumed", false,
                    "approval", snapshot.toMap()));
                return;
            }
            var outcome = turns.resumeApproval(account, sessionId, snapshot, true);
            if (outcome.reason() != null) {
                // 会话忙等未开轮：决策保留，可稍后重试；不能假装已恢复。
                ctx.sendJson(409, Map.of(
                    "error", outcome.error() == null ? "会话忙" : outcome.error(),
                    "reason", outcome.reason().name().toLowerCase(java.util.Locale.ROOT),
                    "resumed", false));
                return;
            }
            approvals.markResumed(account.accountId(), sessionId, approvalId);
            var out = new LinkedHashMap<String, Object>();
            out.put("sessionId", sessionId);
            out.put("resumed", true);
            out.put("turnId", outcome.turnId() == null ? "" : outcome.turnId());
            out.put("text", outcome.text() == null ? "" : outcome.text());
            out.put("awaitingUser", outcome.awaitingUser());
            out.put("stop", outcome.stop() == null ? "" : outcome.stop());
            ctx.sendJson(200, out);
        }
    }

    /**
     * `POST /api/sessions/{id}/approvals` —— 会话级审批答复。
     *
     * <p>body：{@code {"tool":"save_report","granted":true}}。授权后**同一会话内**
     * 该工具不再询问；用 {@code granted:false} 撤销。
     *
     * <p>local 只在内存（重启后重新问）；cloud 为多副本一致会落表，但带 TTL，
     * 归档/永久删除会清理，不会变成永久授权。
     */
    public static final class Approvals implements RouteHandler {
        private final com.jujin.agent.effects.ApprovalGrants grants;

        @Inject
        public Approvals(com.jujin.agent.effects.ApprovalGrants grants) {
            this.grants = grants;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            String sessionId = pathVar(ctx, "id");
            if (sessionId == null || sessionId.isBlank()) throw badRequest("缺少会话 id");

            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) throw badRequest("需要 JSON 请求体");
            String tool = com.jujin.agent.web.support.ApiSupport.strField(body.get("tool"), "tool");
            if (tool == null || tool.isBlank()) throw badRequest("缺少 tool");

            var key = com.jujin.agent.runtime.session.SessionKey.of(
                com.jujin.agent.runtime.identity.RequestContext.require().accountId(), sessionId);
            boolean granted = Boolean.TRUE.equals(body.get("granted"));
            if (granted) grants.grant(key, tool);
            else grants.revoke(key, tool);

            ctx.sendJson(200, Map.of(
                "sessionId", sessionId,
                "tool", tool,
                "granted", granted,
                "grantedTools", grants.granted(key)));
        }
    }


    /**
     * `GET /api/sessions/{id}/questions?status=pending` —— 独立于 turn 的问题列表。
     *
     * <p>问题/回答都从会话事件流折叠，不另存一份状态；刷新页面或断线重连后仍能看到。
     */
    public static final class ListQuestions implements RouteHandler {
        private final com.jujin.agent.harness.question.PendingQuestions questions;
        private final SessionStorePort store;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;

        @Inject
        public ListQuestions(com.jujin.agent.harness.question.PendingQuestions questions,
                             SessionStorePort store,
                             com.jujin.agent.web.support.RequestAccounts requestAccounts) {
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
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;
        private final com.jujin.agent.harness.loop.TurnFactory turns;

        @Inject
        public AnswerQuestion(com.jujin.agent.harness.question.PendingQuestions questions,
                              SessionStorePort store,
                              com.jujin.agent.web.support.RequestAccounts requestAccounts,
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
            String answer = com.jujin.agent.web.support.ApiSupport.strField(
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
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;

        @Inject
        public WithdrawQuestion(com.jujin.agent.harness.question.PendingQuestions questions,
                                SessionStorePort store,
                                com.jujin.agent.web.support.RequestAccounts requestAccounts) {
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

    /**
     * `GET /api/sessions` —— 会话列表（三态一起返回）。
     */
    public static final class ListSessions implements RouteHandler {
        /** 心跳超过该时长视为不活跃。 */
        private static final long STALE_MS = 60_000;


        private final SessionStorePort store;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;
        /**
         * 排队状态就活在这个对象里（{@code TurnFactory} 的计数只是转发）。
         * 直接拿队列而不是拿 {@code TurnFactory}：列表页只读状态，不需要装配一轮对话的一堆依赖。
         */
        private final com.jujin.agent.harness.loop.TurnQueue queue;
        /** 卡住阈值与看门狗同源（同一个配置键），否则改了配置列表说法会对不上。 */
        private final long stallHintMs;

        @Inject
        public ListSessions(SessionStorePort store, com.jujin.agent.web.support.RequestAccounts requestAccounts,
                            com.jujin.agent.harness.loop.TurnQueue queue,
                            @com.jujin.freeway.ioc.annotation.Symbol(
                                "${agent.turn.stall-ms:300000}") long stallHintMs) {
            this.store = store;
            this.requestAccounts = requestAccounts;
            this.queue = queue;
            this.stallHintMs = Math.max(0, stallHintMs);
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String accountId = requestAccounts.id();
            var out = new ArrayList<Map<String, Object>>();
            for (var meta : store.sessions(accountId)) {
                var state = store.state(accountId, meta.sessionId(), STALE_MS);
                var m = new LinkedHashMap<String, Object>();
                m.put("id", meta.sessionId());
                m.put("updatedAt", meta.updatedAt().toString());
                m.put("eventCount", meta.eventCount());
                m.put("turnState", meta.turnState().name());
                // 三态分开给 —— 前端不该自己推导
                m.put("exists", state.exists());
                m.put("visible", state.visible());
                m.put("live", state.live());
                // 排队要能看见：看不见的队列等于没有队列 —— 用户只会觉得"我发了但没反应"。
                // 重启恢复后队列一律是暂停态，这两个字段正是让用户知道"还有 3 条等着续跑"
                // 并找到 /continue 的唯一依据。
                // 还活着但长时间没进展 —— 与 live 分开给：live 只说明进程在，不说明它在动
                long idleMs = store.idleMs(accountId, meta.sessionId(), System.currentTimeMillis());
                m.put("idleMs", idleMs);
                // 在等用户确认的会话：告诉界面"等了多久"，别让一张十分钟前的卡片看起来还新鲜
                long awaitingSince = store.awaitingSinceMs(accountId, meta.sessionId());
                m.put("awaitingMs", awaitingSince < 0 ? -1
                    : Math.max(0, System.currentTimeMillis() - awaitingSince));
                m.put("stalled", stallHintMs > 0 && idleMs >= stallHintMs && state.live());
                int queued = queue.size(com.jujin.agent.runtime.session.SessionKey.of(accountId, meta.sessionId()));
                m.put("queued", queued);
                // 没有待跑的就别报"暂停"：那只是用户上次按过停止留下的位，对界面没有意义
                m.put("queuePaused", queued > 0 && queue.isPaused(com.jujin.agent.runtime.session.SessionKey.of(accountId, meta.sessionId())));
                out.add(m);
            }
            ctx.sendJson(200, Map.of("sessions", out));
        }
    }
}
