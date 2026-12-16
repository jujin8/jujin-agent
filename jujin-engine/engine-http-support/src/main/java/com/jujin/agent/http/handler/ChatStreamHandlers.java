package com.jujin.agent.http.handler;

import com.jujin.agent.harness.loop.TurnFactory;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.runtime.event.ChatStreamProtocol;
import com.jujin.agent.session.Sessions;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;
import java.util.UUID;

/**
 * BFF → Agent 的单请求流式聊天入口。
 *
 * <p>V1 语义：一个 POST 对应一轮 SSE；客户端断开 → 关闭上游 → 取消 TurnRunner。
 * 不排队、不续流、不等待审批。契约见 {@code docs/bff-agent-chat-contract.md}。
 *
 * <p>这里不直接写事件：执行线程通过 {@link TurnFactory#runInteractiveStreaming}
 * 把已写盘的 envelope 旁路给 {@link ChatStreamEncoder}，再由 {@link ChatStreamQueue}
 * 交给 {@code SseEmitter.pipe}。这样文本块生命周期、工具事件和取消都只有一个落点。
 */
public final class ChatStreamHandlers {

    private ChatStreamHandlers() {
    }

    /** {@code POST /internal/v1/chat/stream}。 */
    public static final class Stream implements RouteHandler {

        private static final int MAX_MESSAGE_CHARS = 32_000;

        private final TurnFactory turns;
        private final TurnRunner runner;
        private final RequestAccounts accounts;

        @Inject
        public Stream(TurnFactory turns, TurnRunner runner, RequestAccounts accounts) {
            this.turns = turns;
            this.runner = runner;
            this.accounts = accounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            try {
                requireProtocol(ctx);
                requireSseAccept(ctx);
                requireJson(ctx);

                Map<String, Object> body = ctx.bodyAsJson(Map.class);
                if (body == null) throw reject(400, "INVALID_REQUEST", "需要 JSON 请求体");
                String message = text(body.get("message"));
                if (message == null || message.isBlank()) {
                    throw reject(400, "INVALID_REQUEST", "缺少 message");
                }
                if (message.length() > MAX_MESSAGE_CHARS) {
                    throw reject(400, "MESSAGE_TOO_LONG",
                        "message 超过 " + MAX_MESSAGE_CHARS + " 字符");
                }
                if (body.containsKey("accountId") || body.containsKey("userId")) {
                    throw reject(400, "ACCOUNT_IN_BODY",
                        "账户只能来自 agent JWT，不能放在 body");
                }
                rejectUnsupported(body);

                String sessionId = text(body.get("sessionId"));
                if (sessionId == null || sessionId.isBlank()) {
                    sessionId = Sessions.main();
                } else if (!sessionId.matches("[A-Za-z0-9._-]{1,64}")) {
                    throw reject(400, "INVALID_REQUEST",
                        "sessionId 只允许字母、数字、点、下划线和短横线（1–64）");
                }

                AccountContext account = accounts.require();
                if (runner.isRunning(account.accountId(), sessionId)) {
                    throw reject(409, "SESSION_BUSY", "会话正在执行另一轮");
                }

                String requestId = requestId(ctx);
                String turnId = com.jujin.agent.runtime.event.TurnIds.newId();
                String sid = sessionId;
                var queue = new ChatStreamQueue(
                    () -> runner.cancelIfTurn(account.accountId(), sid, turnId));
                var encoder = new ChatStreamEncoder(turnId, sid, requestId, queue::offer);
                encoder.start();

                Thread.ofVirtual().name("chat-stream-" + turnId).start(() -> {
                    try {
                        if (!queue.awaitSubscriber(5_000) || queue.isCancelled()) {
                            encoder.fail(new java.io.IOException(
                                "SSE 客户端在 5 秒内未订阅或已断开，本轮未执行"));
                            return;
                        }
                        var outcome = turns.runInteractiveStreaming(
                            account, sid, message, false, encoder::accept, queue::isCancelled,
                            turnId);
                        persistBill(turnId, account.accountId(), sid, outcome);
                        encoder.finish(outcome);
                    } catch (Throwable error) {
                        encoder.fail(error);
                    } finally {
                        queue.complete();
                    }
                });

                ctx.setHeader("X-Accel-Buffering", "no");
                ctx.setHeader(ChatStreamProtocol.VERSION_HEADER,
                    Integer.toString(ChatStreamProtocol.VERSION));
                ctx.setHeader(ChatStreamProtocol.REQUEST_ID_HEADER, requestId);
                try (var emitter = ctx.sse()) {
                    emitter.pipe(queue);
                } catch (java.io.IOException e) {
                    runner.cancelIfTurn(account.accountId(), sid, turnId);
                    throw e;
                }
            } catch (Reject reject) {
                ctx.sendJson(reject.status, Map.of(
                    "error", reject.getMessage(),
                    "code", reject.code,
                    "requestId", requestId(ctx)));
            }
        }

        /** 账单先落会话事件，SSE 是否还活着都不影响 BFF 事后按 turnId 对账。 */
        private void persistBill(String turnId, String accountId, String sessionId,
                                 TurnFactory.TurnOutcome outcome) {
            if (outcome == null || outcome.billing() == null) return;
            var data = new java.util.LinkedHashMap<String, Object>();
            data.put("turnId", turnId);
            data.put("billing", outcome.billing().toMap());
            data.put("usage", usageMap(outcome.billing().usage()));
            if (!outcome.billing().usageByModel().isEmpty()) {
                data.put("usageByModel", outcome.billing().usageByModel().stream().map(line -> {
                    var item = new java.util.LinkedHashMap<String, Object>();
                    item.put("model", line.model());
                    item.putAll(usageMap(line.usage()));
                    return item;
                }).toList());
            }
            try {
                runner.recorderFor(accountId, sessionId, null, turnId)
                    .progress("turn_bill", data);
            } catch (RuntimeException e) {
                // 账单落盘失败不能把已经完成的回答改成失败；BFF 会记录为待对账。
                org.slf4j.LoggerFactory.getLogger(ChatStreamHandlers.class)
                    .warn("turn_bill 写入失败 turn={}: {}", turnId, e.getMessage());
            }
        }

        private static java.util.Map<String, Object> usageMap(
                com.jujin.agent.runtime.core.ModelUsage usage) {
            if (usage == null) return java.util.Map.of();
            var map = new java.util.LinkedHashMap<String, Object>();
            map.put("inputTokens", usage.inputTokens());
            map.put("outputTokens", usage.outputTokens());
            map.put("cacheCreationTokens", usage.cacheCreationTokens());
            map.put("cacheReadTokens", usage.cacheReadTokens());
            return map;
        }

        private static void requireProtocol(HttpExchange ctx) throws Reject {
            String protocol = ctx.header(ChatStreamProtocol.VERSION_HEADER)
                .map(String::strip).orElse("");
            if (!Integer.toString(ChatStreamProtocol.VERSION).equals(protocol)) {
                throw reject(426, "PROTOCOL_VERSION_UNSUPPORTED",
                    "不支持的 Agent 流式协议版本；支持 " + ChatStreamProtocol.VERSION);
            }
        }

        private static void requireSseAccept(HttpExchange ctx) throws Reject {
            String accept = ctx.header("Accept").orElse("").toLowerCase(java.util.Locale.ROOT);
            if (!accept.contains("text/event-stream")) {
                throw reject(406, "NOT_ACCEPTABLE",
                    "流式聊天需要 Accept: text/event-stream");
            }
        }

        private static void requireJson(HttpExchange ctx) throws Reject {
            String contentType = ctx.header("Content-Type").orElse("")
                .toLowerCase(java.util.Locale.ROOT);
            if (!contentType.startsWith("application/json")) {
                throw reject(415, "UNSUPPORTED_MEDIA_TYPE",
                    "请求体必须是 application/json");
            }
        }

        private static void rejectUnsupported(Map<String, Object> body) throws Reject {
            Object attachments = body.get("attachments");
            if (attachments instanceof java.util.Collection<?> c && !c.isEmpty()) {
                throw reject(400, "UNSUPPORTED_ATTACHMENTS", "V1 不支持附件");
            }
            Object options = body.get("options");
            if (options == null) return;
            if (!(options instanceof Map<?, ?> map)) {
                throw reject(400, "INVALID_REQUEST", "options 必须是对象");
            }
            if (Boolean.TRUE.equals(map.get("hitl"))) {
                throw reject(400, "UNSUPPORTED_OPTION", "V1 不支持 HITL");
            }
            if (Boolean.TRUE.equals(map.get("thinking"))) {
                throw reject(400, "UNSUPPORTED_OPTION", "V1 不支持 thinking 流");
            }
            if (Boolean.TRUE.equals(map.get("search"))) {
                throw reject(400, "UNSUPPORTED_OPTION", "V1 不支持搜索开关");
            }
            Object model = map.get("model");
            if (model != null && !"default".equals(String.valueOf(model))) {
                throw reject(400, "UNSUPPORTED_OPTION", "V1 不支持按请求选择模型");
            }
        }

        private static String requestId(HttpExchange ctx) {
            String id = ctx.header(ChatStreamProtocol.REQUEST_ID_HEADER)
                .map(String::strip).filter(s -> !s.isEmpty()).orElse("");
            return id.isEmpty() ? "req_" + UUID.randomUUID() : id;
        }

        private static String text(Object value) {
            return value == null ? null : String.valueOf(value);
        }

        private static Reject reject(int status, String code, String message) {
            return new Reject(status, code, message);
        }

        /** 校验失败：已经确定是流开始前，写普通 JSON。 */
        private static final class Reject extends RuntimeException {
            private final int status;
            private final String code;

            Reject(int status, String code, String message) {
                super(message, null, false, false);
                this.status = status;
                this.code = code;
            }
        }
    }
}
