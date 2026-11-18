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
 * 会话队列控制：中止、继续、排空。
 *
 * <p>从原 {@code SessionHandlers}（832 行）按职责拆出；路由与 DI 构造不变，
 * 只按会话生命周期/队列/审批/问题分组，降低单文件 review 与变更放大。
 */
public final class SessionQueueHandlers {

    private SessionQueueHandlers() {}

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
}
