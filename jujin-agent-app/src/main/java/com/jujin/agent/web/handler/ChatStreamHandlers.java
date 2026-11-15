package com.jujin.agent.web.handler;

import com.jujin.agent.runtime.event.ChatStreamProtocol;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;

import java.util.Map;

/**
 * BFF → Agent 流式聊天入口的**协议占位**。
 *
 * <p>契约见 {@code docs/bff-agent-chat-contract.md}。这里先落地：
 * <ul>
 *   <li>路径 {@code POST /internal/v1/chat/stream}；</li>
 *   <li>{@code X-Agent-Protocol} 版本协商；</li>
 *   <li>{@code Accept: text/event-stream} 校验；</li>
 *   <li>未实现时明确返回 501，不假装流式成功、不产生空 SSE。</li>
 * </ul>
 *
 * <p>真正的 SSE 执行（TurnRunner + 取消 + turn_end.billing）在下一步接入；
 * 当前返回 501 是为了让 BFF 可以先按契约联调错误路径，而不是把未实现伪装成 200。
 */
public final class ChatStreamHandlers {

    private ChatStreamHandlers() {
    }

    /** {@code POST /internal/v1/chat/stream} —— V1 流式入口。 */
    public static final class Stream implements RouteHandler {

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String protocol = ctx.header(ChatStreamProtocol.VERSION_HEADER)
                .map(String::strip).orElse("");
            if (!Integer.toString(ChatStreamProtocol.VERSION).equals(protocol)) {
                ctx.sendJson(426, Map.of(
                    "error", "不支持的 Agent 流式协议版本",
                    "code", "PROTOCOL_VERSION_UNSUPPORTED",
                    "supported", ChatStreamProtocol.VERSION));
                return;
            }

            String accept = ctx.header("Accept").orElse("");
            if (!accept.toLowerCase(java.util.Locale.ROOT).contains("text/event-stream")) {
                ctx.sendJson(406, Map.of(
                    "error", "流式聊天需要 Accept: text/event-stream",
                    "code", "NOT_ACCEPTABLE"));
                return;
            }

            // 明确占位：不启动 TurnFactory，不写 user message，不产生任何 SSE 帧。
            ctx.sendJson(501, Map.of(
                "error", "流式聊天尚未实现",
                "code", ChatStreamProtocol.NOT_IMPLEMENTED,
                "protocol", ChatStreamProtocol.VERSION));
        }
    }
}
