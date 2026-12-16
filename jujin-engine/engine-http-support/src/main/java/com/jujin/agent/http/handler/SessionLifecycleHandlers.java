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
 * 会话生命周期与事件流：列表、状态、回退、SSE。
 *
 * <p>从原 {@code SessionHandlers}（832 行）按职责拆出；路由与 DI 构造不变，
 * 只按会话生命周期/队列/审批/问题分组，降低单文件 review 与变更放大。
 */
public final class SessionLifecycleHandlers {

    private SessionLifecycleHandlers() {}

    /**
     * `GET /api/sessions/{id}/events?after=N` —— 会话事件流（SSE）。
     *
     * <p>先回放 {@code after} 之后的历史，再接直播；客户端拿到的每帧 {@code id} 都是 seq。
     */
    public static final class Events implements RouteHandler {
        private final SessionStorePort store;
        private final SessionHub hub;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        @Inject
        public Events(SessionStorePort store, SessionHub hub,
                      com.jujin.agent.http.support.RequestAccounts requestAccounts) {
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
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        @Inject
        public Status(SessionStorePort store,
                      com.jujin.agent.harness.loop.SessionStatusService status,
                      com.jujin.agent.http.support.RequestAccounts requestAccounts) {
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
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        private final SessionHub hub;
        private final com.jujin.agent.harness.loop.TurnLeaseStore leases;
        /** rewind 的租约代数仅需唯一；与 TurnRunner 的代数不需要共用。 */
        private static final java.util.concurrent.atomic.AtomicLong REWIND_GENERATION =
            new java.util.concurrent.atomic.AtomicLong(
                java.util.concurrent.ThreadLocalRandom.current()
                    .nextLong(1, Long.MAX_VALUE - 1_000_000L));

        @Inject
        public Rewind(SessionStorePort store,
                      com.jujin.agent.harness.loop.SessionStatusService status,
                      com.jujin.agent.http.support.RequestAccounts requestAccounts,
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
            String throughTurnId = com.jujin.agent.http.support.ApiSupport.strField(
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
                String reason = com.jujin.agent.http.support.ApiSupport.strField(
                    body.get("reason"), "reason");
                if (reason == null) reason = "";
                if (reason.length() > 500) reason = reason.substring(0, 500);

                var data = new LinkedHashMap<String, Object>();
                data.put("throughTurnId", t.turnId());
                data.put("cutSeq", t.cutSeq());
                data.put("hiddenTurns", t.hiddenTurns());
                data.put("reason", reason);
                // 回退标记必须可见成败：不能经 SessionRecorder.progress 吞掉写盘异常后仍回 200。
                store.appendNext(accountId, sessionId,
                    s -> new com.jujin.agent.runtime.event.EventProtocol.Envelope(
                        com.jujin.agent.runtime.event.EventProtocol.VERSION, s,
                        com.jujin.agent.runtime.event.SessionEventType.MESSAGE_REWIND.type(),
                        System.currentTimeMillis(), data),
                    e -> hub.publish(accountId, sessionId, e));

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
     * `GET /api/sessions` —— 会话列表（三态一起返回）。
     */
    public static final class ListSessions implements RouteHandler {
        /** 心跳超过该时长视为不活跃。 */
        private static final long STALE_MS = 60_000;


        private final SessionStorePort store;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        /**
         * 排队状态就活在这个对象里（{@code TurnFactory} 的计数只是转发）。
         * 直接拿队列而不是拿 {@code TurnFactory}：列表页只读状态，不需要装配一轮对话的一堆依赖。
         */
        private final com.jujin.agent.harness.loop.TurnQueue queue;
        /** 卡住阈值与看门狗同源（同一个配置键），否则改了配置列表说法会对不上。 */
        private final long stallHintMs;

        @Inject
        public ListSessions(SessionStorePort store, com.jujin.agent.http.support.RequestAccounts requestAccounts,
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
