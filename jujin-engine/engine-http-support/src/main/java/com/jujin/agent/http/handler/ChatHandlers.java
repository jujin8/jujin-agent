package com.jujin.agent.http.handler;

import static com.jujin.agent.http.support.ApiSupport.badRequest;

import com.jujin.agent.session.SessionStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.agent.http.support.ApiSupport;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/**
 * Chat相关HTTP端点
 */
public final class ChatHandlers {

    /** 归档/永久删除借用的会话租约代数；与 TurnRunner 的代数不需要共用。 */
    private static final java.util.concurrent.atomic.AtomicLong ADMIN_GENERATION =
        new java.util.concurrent.atomic.AtomicLong(
            java.util.concurrent.ThreadLocalRandom.current()
                .nextLong(1, Long.MAX_VALUE - 1_000_000L));

    private ChatHandlers() {}

    /**
     * POST /api/chat - 发送消息
     */
    public static final class SendMessage implements RouteHandler {
        private final com.jujin.agent.harness.loop.TurnFactory turns;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        public SendMessage(@Inject com.jujin.agent.harness.loop.TurnFactory turns,
                           @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.turns = turns;
            this.requestAccounts = requestAccounts;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) throw badRequest("需要 JSON 请求体");
            String message = ApiSupport.strField(body.get("message"), "message");
            if (message == null || message.isBlank()) throw badRequest("缺少 message");

            String sessionId = sessionId(body);
            // 装配（策略/消息记录/失败判定）全在 TurnFactory —— 同步与异步只有执行方式不同
            var outcome = turns.runInteractive(requestAccounts.require(), sessionId, message,
                Boolean.TRUE.equals(body.get("hitl")));
            if (!outcome.ok()) {
                // 忙碌 ≠ 失败：409 让客户端知道"稍后重试"，502 会让它以为服务挂了。
                // 原因要**结构化**回给客户端（busy / not_deferrable 的重试策略相反），
                // 不能只给一句话让它猜。
                if (outcome.reason() != null) {
                    ctx.sendJson(409, java.util.Map.of(
                        "error", outcome.error() == null ? "会话忙" : outcome.error(),
                        "reason", outcome.reason().name().toLowerCase(java.util.Locale.ROOT),
                        // BUSY 可以稍后重试；NOT_DEFERRABLE 不能（程序轮次不排队）。
                        "retryable", outcome.reason() == com.jujin.agent.harness.loop
                            .RejectReason.BUSY));
                    return;
                }
                // 失败要明确告诉调用方，不能回 200 + 空文本
                throw new com.jujin.agent.http.support.ApiException(502, "这一轮执行失败：" + outcome.error());
            }
            // awaitingUser：这一轮在等用户答复（例如审批）—— 客户端据此弹卡片，
            // 而不是把"已回复"当成"已经结束"。
            // aborted：用户按了停止。文本可能只是半截，客户端据此决定要不要显示"已停止"
            // —— 把它当正常回复显示，用户会以为模型自己说完了。
            ctx.sendJson(200, Map.of("type", "TEXT",
                "sessionId", sessionId,
                "turnId", outcome.turnId() == null ? "" : outcome.turnId(),
                "text", outcome.text() == null ? "" : outcome.text(),
                "awaitingUser", outcome.awaitingUser(),
                "aborted", outcome.aborted(),
                "stop", outcome.stop() == null ? "" : outcome.stop(),
                "incomplete", "MAX_TOKENS".equals(outcome.stop()),
                "citations", com.jujin.agent.runtime.core.AgentCitationRegistry
                    .toMaps(outcome.citations())));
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
        private final com.jujin.agent.harness.loop.TurnFactory turns;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        @Inject
        public SendMessageAsync(@Inject com.jujin.agent.harness.loop.TurnFactory turns,
                                @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.turns = turns;
            this.requestAccounts = requestAccounts;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) throw badRequest("需要 JSON 请求体");
            String message = ApiSupport.strField(body.get("message"), "message");
            if (message == null || message.isBlank()) throw badRequest("缺少 message");

            String sessionId = sessionId(body);
            var accepted = turns.submitInteractive(requestAccounts.require(), sessionId, message,
                Boolean.TRUE.equals(body.get("hitl")));

            if (!accepted.accepted()) {
                // HITL 未处理/会话已归档不是容量问题；不能回 429 引导用户重发。
                boolean nonRetryable = accepted.reason() != null
                    && (accepted.reason().contains("工具审批")
                        || accepted.reason().contains("已归档"));
                // 忙 ≠ 出错：用 429 让客户端知道"可以重试"，而不是 500
                ctx.sendJson(nonRetryable ? 409 : 429, Map.of(
                    "accepted", false, "reason", accepted.reason(), "sessionId", sessionId,
                    "retryable", !nonRetryable));
                return;
            }
            ctx.sendJson(202, acceptedBody(accepted.reason(), sessionId, eventsBase(ctx)));
        }
    }

    /**
     * 202 受理体。
     *
     * <p>抽成静态方法是为了能单测：`Map.of` **不接受 null 值** —— 不排队时
     * `queuePosition` 为 null，直接塞进 Map.of 会把每一次正常提交都变成 500
     * （实测踩到：第一条消息 HTTP 500，日志里是 Map.of 的 NPE）。
     */
    /** 发送入口的 sessionId：显式传入优先，省略仍落到主会话；只允许安全字符。 */
    static String sessionId(Map<String, Object> body) {
        String raw = ApiSupport.strField(body == null ? null : body.get("sessionId"), "sessionId");
        if (raw == null || raw.isBlank()) return com.jujin.agent.session.Sessions.main();
        String sid = raw.strip();
        if (!sid.matches("[A-Za-z0-9._-]{1,64}")) {
            throw badRequest("sessionId 只允许字母、数字、点、下划线和短横线（1–64）");
        }
        return sid;
    }

    static Map<String, Object> acceptedBody(String reason, String sessionId) {
        return acceptedBody(reason, sessionId, "/api/sessions/");
    }

    /** 内部调用返回 internal 事件路径，BFF 不需要再把 /api 重写成 /internal。 */
    static Map<String, Object> acceptedBody(String reason, String sessionId, String eventsBase) {
        // reason 形如 queued(2)：已排队，位置即"前面还有几条"。客户端据此显示"排队中"，
        // 并且**不要再发一遍** —— 这条消息已经受理了。
        boolean queued = reason != null && reason.startsWith("queued(");
        var m = new java.util.LinkedHashMap<String, Object>();
        m.put("accepted", true);
        m.put("sessionId", sessionId);
        m.put("queued", queued);
        // 已受理（含排队）：客户端不要再发一遍。
        m.put("retryable", false);
        if (queued) m.put("queuePosition", reason);
        // 客户端据此订阅事件流（含断线重连的 after 语义）
        m.put("eventsPath", eventsBase + sessionId + "/events");
        return m;
    }

    private static String eventsBase(HttpExchange ctx) {
        String path = ctx.path();
        return path != null && path.startsWith("/internal/")
            ? "/internal/v1/sessions/" : "/api/sessions/";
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
        private final SessionStorePort sessions;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        @Inject
        public GetHistory(@Inject SessionStorePort sessions,
                          @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.sessions = sessions;
            this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String userId = requestAccounts.id();
            // 归档会话默认不出现在普通历史里；归档管理/恢复场景可显式 includeArchived=true。
            boolean includeArchived = "true".equalsIgnoreCase(
                ctx.queryParam("includeArchived").orElse(""));
            var out = new java.util.ArrayList<Map<String, Object>>();
            for (var meta : sessions.sessions(userId)) {
                if (!includeArchived && !meta.visible()) continue;
                var msgs = new java.util.ArrayList<Map<String, Object>>();
                var all = sessions.messages(userId, meta.sessionId());
                // 只回最近 100 条：历史可能很长，分页不在这一版
                int from = Math.max(0, all.size() - 100);
                for (var m : all.subList(from, all.size())) {
                    var item = new java.util.LinkedHashMap<String, Object>();
                    item.put("role", m.role());
                    item.put("content", m.text());
                    item.put("at", java.time.Instant.ofEpochMilli(m.at()).toString());
                    if (m.citations() != null && !m.citations().isEmpty()) {
                        item.put("citations", com.jujin.agent.runtime.core.AgentCitationRegistry
                            .toMaps(m.citations()));
                    }
                    if (m.stop() != null && !m.stop().isBlank()) item.put("stop", m.stop());
                    if (m.kind() != null && !m.kind().isBlank()) item.put("kind", m.kind());
                    if (m.turnId() != null && !m.turnId().isBlank()) item.put("turnId", m.turnId());
                    if (!m.usable()) item.put("usable", false);
                    msgs.add(item);
                }
                var rawEvents = sessions.events(userId, meta.sessionId());
                var rewind = com.jujin.agent.session.SessionRewind.latest(rawEvents);
                var item = new java.util.LinkedHashMap<String, Object>();
                item.put("sessionId", meta.sessionId());
                item.put("updatedAt", meta.updatedAt().toString());
                item.put("messageCount", all.size());
                item.put("rawMessageCount", rawEvents.stream()
                    .filter(e -> "message".equals(e.type())).count());
                item.put("turnState", meta.turnState().name());
                item.put("visible", meta.visible());
                item.put("messages", msgs);
                if (rewind.isPresent()) {
                    var r = rewind.get();
                    item.put("rewoundThroughTurnId", r.throughTurnId());
                    item.put("rewoundAt", java.time.Instant.ofEpochMilli(r.at()).toString());
                    item.put("hiddenTurns", r.hiddenTurns());
                    item.put("hiddenMessageCount", r.hiddenMessages());
                    item.put("rewind", Map.of(
                        "throughTurnId", r.throughTurnId(),
                        "cutSeq", r.cutSeq(),
                        "hiddenTurns", r.hiddenTurns(),
                        "hiddenMessageCount", r.hiddenMessages(),
                        "at", java.time.Instant.ofEpochMilli(r.at()).toString()));
                }
                out.add(item);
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
        private final SessionStorePort sessions;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        private final com.jujin.agent.harness.loop.TurnQueue queue;
        private final com.jujin.agent.effects.ApprovalGrants grants;
        private final com.jujin.agent.harness.loop.TurnLeaseStore leases;

        public ClearSession(SessionStorePort sessions,
                            com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this(sessions, requestAccounts, new com.jujin.agent.harness.loop.TurnQueue(),
                new com.jujin.agent.effects.ApprovalGrants(), null);
        }

        public ClearSession(SessionStorePort sessions,
                            com.jujin.agent.http.support.RequestAccounts requestAccounts,
                            com.jujin.agent.harness.loop.TurnQueue queue,
                            com.jujin.agent.effects.ApprovalGrants grants) {
            this(sessions, requestAccounts, queue, grants, null);
        }

        @Inject
        public ClearSession(@Inject SessionStorePort sessions,
                            @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts,
                            com.jujin.agent.harness.loop.TurnQueue queue,
                            com.jujin.agent.effects.ApprovalGrants grants,
                            com.jujin.agent.harness.loop.TurnLeaseStore leases) {
            this.sessions = sessions;
            this.requestAccounts = requestAccounts;
            this.queue = queue == null ? new com.jujin.agent.harness.loop.TurnQueue() : queue;
            this.grants = grants == null ? new com.jujin.agent.effects.ApprovalGrants() : grants;
            this.leases = leases == null
                ? new com.jujin.agent.harness.loop.InMemoryTurnLeaseStore() : leases;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String userId = requestAccounts.id();
            String sessionId = ApiSupport.strField(ctx.queryParam("sessionId").orElse(null), "sessionId");
            if (sessionId == null || sessionId.isBlank()) {
                sessionId = com.jujin.agent.session.Sessions.main();
            }
            if (!sessions.exists(userId, sessionId)) {
                ctx.sendJson(404, new com.jujin.agent.http.dto.SessionViews.Archived(
                    false, null, null, sessionId, null, null, null,
                    "会话不存在：" + sessionId, null));
                return;
            }
            // 与 TurnRunner 共用会话租约：检查 + 归档期间不允许新轮次启动，
            // 避免刚确认“没在跑”就被并发轮次写入一个已归档会话。
            var key = com.jujin.agent.runtime.session.SessionKey.of(userId, sessionId);
            long generation = ADMIN_GENERATION.incrementAndGet();
            if (!leases.tryStart(key, generation)) {
                ctx.sendJson(409, new com.jujin.agent.http.dto.SessionViews.Archived(
                    false, false, null, sessionId, null, null, null,
                    "会话正在执行，请先停止或等这一轮结束再归档", "SESSION_RUNNING"));
                return;
            }
            try {
                if (!sessions.exists(userId, sessionId)) {
                    ctx.sendJson(404, new com.jujin.agent.http.dto.SessionViews.Archived(
                        false, null, null, sessionId, null, null, null,
                        "会话不存在：" + sessionId, null));
                    return;
                }
                // 运行中的会话不能被“归档”成一个用户看不见、但后台仍在写的对象。
                // 先停止/等这一轮结束，再归档；否则用户会以为已经清空。
                if (sessions.live(userId, sessionId,
                        com.jujin.agent.session.SessionStore.LIVE_STALE_MS)) {
                    ctx.sendJson(409, new com.jujin.agent.http.dto.SessionViews.Archived(
                        false, false, null, sessionId, null, null, null,
                        "会话正在执行，请先停止或等这一轮结束再归档", "SESSION_RUNNING"));
                    return;
                }
                var queued = sessions.loadQueue(userId, sessionId);
                int queuedCount = Math.max(queued == null ? 0 : queued.items().size(),
                    queue.size(key));
                if (queuedCount > 0) {
                    ctx.sendJson(409, new com.jujin.agent.http.dto.SessionViews.Archived(
                        false, false, null, sessionId, null, null, queuedCount,
                        "会话还有 " + queuedCount + " 条排队输入，请先处理完或停止队列再归档",
                        "SESSION_QUEUED"));
                    return;
                }
                int count = sessions.messages(userId, sessionId).size();
                boolean alreadyArchived = !sessions.visible(userId, sessionId);
                if (!alreadyArchived) {
                    sessions.setVisible(userId, sessionId, false);
                    if (sessions.visible(userId, sessionId)) {
                        ctx.sendJson(500, new com.jujin.agent.http.dto.SessionViews.Archived(
                            false, false, null, sessionId, null, null, null,
                            "归档写入失败，会话仍可见", "ARCHIVE_FAILED"));
                        return;
                    }
                }
                // 归档后会话不再接受新操作；会话级授权不能跨归档继续生效。
                grants.clear(key);
                // 归档后必须给客户端一个可写的“新会话 id”。main 是固定 id，不能原地复活；
                // 否则下一条消息会写进已归档的 main，普通历史里看不到。
                ctx.sendJson(200, new com.jujin.agent.http.dto.SessionViews.Archived(
                    true, true, alreadyArchived, sessionId,
                    com.jujin.agent.session.Sessions.next(), count, null, null, null));
            } finally {
                leases.finish(key, generation);
            }
        }
    }

    /**
     * `POST /api/chat/session/restore?sessionId=...` —— 把归档会话恢复为可见。
     *
     * <p>归档不是物理删除，恢复只改可见性，不重写/复制事件。恢复后客户端可以正常
     * 打开历史；如果恢复的是 main，下一条发送仍由调用方显式传 sessionId，避免
     * 和新会话混写。
     */
    public static final class RestoreSession implements RouteHandler {
        private final SessionStorePort sessions;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        @Inject
        public RestoreSession(@Inject SessionStorePort sessions,
                              @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.sessions = sessions;
            this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String userId = requestAccounts.id();
            String sessionId = ApiSupport.strField(ctx.queryParam("sessionId").orElse(null), "sessionId");
            if (sessionId == null || sessionId.isBlank()) {
                sessionId = com.jujin.agent.session.Sessions.main();
            }
            if (!sessions.exists(userId, sessionId)) {
                ctx.sendJson(404, new com.jujin.agent.http.dto.SessionViews.Restored(
                    false, false, null, sessionId, "会话不存在：" + sessionId,
                    "SESSION_NOT_FOUND"));
                return;
            }
            boolean alreadyVisible = sessions.visible(userId, sessionId);
            if (!alreadyVisible) {
                sessions.setVisible(userId, sessionId, true);
                if (!sessions.visible(userId, sessionId)) {
                    ctx.sendJson(500, new com.jujin.agent.http.dto.SessionViews.Restored(
                        false, false, null, sessionId, "恢复写入失败，会话仍不可见",
                        "RESTORE_FAILED"));
                    return;
                }
            }
            ctx.sendJson(200, new com.jujin.agent.http.dto.SessionViews.Restored(
                true, true, alreadyVisible, sessionId, null, null));
        }
    }

    /**
     * `DELETE /api/chat/session/permanent?sessionId=...&confirm=true`
     * —— 永久删除一个**已归档**会话。
     *
     * <p>这是不可恢复操作。必须同时满足：已归档、无运行、无排队、显式 confirm；
     * 任一不满足都拒绝，且不动存储。事件、meta、队列一起删；会话级授权与插话邮箱
     * 也一并清理。
     */
    public static final class PermanentDeleteSession implements RouteHandler {
        private final SessionStorePort sessions;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        private final com.jujin.agent.effects.ApprovalGrants grants;
        private final com.jujin.agent.harness.loop.SteerMailbox steer;
        private final com.jujin.agent.harness.loop.TurnQueue queue;
        private final com.jujin.agent.harness.loop.TurnLeaseStore leases;

        public PermanentDeleteSession(SessionStorePort sessions,
                                      com.jujin.agent.http.support.RequestAccounts requestAccounts,
                                      com.jujin.agent.effects.ApprovalGrants grants,
                                      com.jujin.agent.harness.loop.SteerMailbox steer) {
            this(sessions, requestAccounts, grants, steer,
                new com.jujin.agent.harness.loop.TurnQueue(), null);
        }

        public PermanentDeleteSession(SessionStorePort sessions,
                                      com.jujin.agent.http.support.RequestAccounts requestAccounts,
                                      com.jujin.agent.effects.ApprovalGrants grants,
                                      com.jujin.agent.harness.loop.SteerMailbox steer,
                                      com.jujin.agent.harness.loop.TurnQueue queue) {
            this(sessions, requestAccounts, grants, steer, queue, null);
        }

        @Inject
        public PermanentDeleteSession(SessionStorePort sessions,
                                      com.jujin.agent.http.support.RequestAccounts requestAccounts,
                                      com.jujin.agent.effects.ApprovalGrants grants,
                                      com.jujin.agent.harness.loop.SteerMailbox steer,
                                      com.jujin.agent.harness.loop.TurnQueue queue,
                                      com.jujin.agent.harness.loop.TurnLeaseStore leases) {
            this.sessions = sessions;
            this.requestAccounts = requestAccounts;
            this.grants = grants;
            this.steer = steer;
            this.queue = queue == null ? new com.jujin.agent.harness.loop.TurnQueue() : queue;
            this.leases = leases == null
                ? new com.jujin.agent.harness.loop.InMemoryTurnLeaseStore() : leases;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String userId = requestAccounts.id();
            String sessionId = ApiSupport.strField(ctx.queryParam("sessionId").orElse(null), "sessionId");
            if (sessionId == null || sessionId.isBlank()) {
                throw badRequest("必须显式指定 sessionId（永久删除不做默认 main）");
            }
            if (!sessionId.matches("[A-Za-z0-9._-]{1,64}")) {
                throw badRequest("sessionId 只允许字母、数字、点、下划线和短横线（1–64）");
            }
            if (!"true".equalsIgnoreCase(ctx.queryParam("confirm").orElse(""))) {
                ctx.sendJson(400, new com.jujin.agent.http.dto.SessionViews.Purged(
                    false, false, sessionId, null, null,
                    "永久删除需要显式 confirm=true", "CONFIRM_REQUIRED"));
                return;
            }
            if (!sessions.exists(userId, sessionId)) {
                ctx.sendJson(404, new com.jujin.agent.http.dto.SessionViews.Purged(
                    false, false, sessionId, null, null,
                    "会话不存在：" + sessionId, "SESSION_NOT_FOUND"));
                return;
            }
            if (sessions.visible(userId, sessionId)) {
                ctx.sendJson(409, new com.jujin.agent.http.dto.SessionViews.Purged(
                    false, false, sessionId, null, null,
                    "只能永久删除已归档会话；请先归档", "SESSION_NOT_ARCHIVED"));
                return;
            }
            // 与 TurnRunner 共用会话租约：检查 + purge 期间不允许新轮次启动。
            var key = com.jujin.agent.runtime.session.SessionKey.of(userId, sessionId);
            long generation = ADMIN_GENERATION.incrementAndGet();
            if (!leases.tryStart(key, generation)) {
                ctx.sendJson(409, new com.jujin.agent.http.dto.SessionViews.Purged(
                    false, false, sessionId, null, null,
                    "会话正在执行，不能永久删除", "SESSION_RUNNING"));
                return;
            }
            try {
                if (!sessions.exists(userId, sessionId)) {
                    ctx.sendJson(404, new com.jujin.agent.http.dto.SessionViews.Purged(
                        false, false, sessionId, null, null,
                        "会话不存在：" + sessionId, "SESSION_NOT_FOUND"));
                    return;
                }
                if (sessions.visible(userId, sessionId)) {
                    ctx.sendJson(409, new com.jujin.agent.http.dto.SessionViews.Purged(
                        false, false, sessionId, null, null,
                        "只能永久删除已归档会话；请先归档", "SESSION_NOT_ARCHIVED"));
                    return;
                }
                if (sessions.live(userId, sessionId,
                        com.jujin.agent.session.SessionStore.LIVE_STALE_MS)) {
                    ctx.sendJson(409, new com.jujin.agent.http.dto.SessionViews.Purged(
                        false, false, sessionId, null, null,
                        "会话正在执行，不能永久删除", "SESSION_RUNNING"));
                    return;
                }
                var queued = sessions.loadQueue(userId, sessionId);
                int queuedCount = Math.max(queued == null ? 0 : queued.items().size(),
                    queue.size(key));
                if (queuedCount > 0) {
                    ctx.sendJson(409, new com.jujin.agent.http.dto.SessionViews.Purged(
                        false, false, sessionId, null, queuedCount,
                        "会话还有 " + queuedCount + " 条排队输入，不能永久删除",
                        "SESSION_QUEUED"));
                    return;
                }
                int count = sessions.messages(userId, sessionId).size();
                if (!sessions.purge(userId, sessionId)) {
                    ctx.sendJson(500, new com.jujin.agent.http.dto.SessionViews.Purged(
                        false, false, sessionId, null, null,
                        "会话永久删除失败，存储未确认清空", "PURGE_FAILED"));
                    return;
                }
                grants.clear(key);
                steer.clear(key);
                queue.clear(key);
                org.slf4j.LoggerFactory.getLogger(ChatHandlers.class)
                    .warn("[session] 永久删除 account={} session={} messages={}",
                        userId, sessionId, count);
                ctx.sendJson(200, new com.jujin.agent.http.dto.SessionViews.Purged(
                    true, true, sessionId, count, null, null, null));
            } finally {
                leases.finish(key, generation);
            }
        }
    }
}
