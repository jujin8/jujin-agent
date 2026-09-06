package com.jujin.agent.web.handler;

import static com.jujin.agent.web.ApiSupport.badRequest;

import com.jujin.agent.chat.ChatAgent;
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
        private final ChatAgent chatAgent;

        public SendMessage(@Inject ChatAgent chatAgent) {
            this.chatAgent = chatAgent;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpContext ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) {
                throw badRequest("需要 JSON 请求体");
            }
            String userId = ApiSupport.strField(body.getOrDefault("userId", "default"), "userId");
            String message = ApiSupport.strField(body.get("message"), "message");

            if (message == null || message.isBlank()) {
                throw badRequest("缺少 message");
            }

            ChatAgent.ChatResponse response = chatAgent.chat(userId, message);

            ctx.sendJson(200, serializeResponse(response));
        }
    }

    /**
     * GET /api/chat/history - 获取对话历史
     */
    public static final class GetHistory implements RouteHandler {
        private final ChatAgent chatAgent;

        public GetHistory(@Inject ChatAgent chatAgent) {
            this.chatAgent = chatAgent;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            String userId = ctx.queryParam("userId").orElse("default");

            // 返回用户全部会话（最新在前），每会话带消息列表（上限 100）
            var sessions = chatAgent.memory().sessionsOf(userId);
            var out = new java.util.ArrayList<Map<String, Object>>();
            for (var s : sessions) {
                var msgs = new java.util.ArrayList<Map<String, Object>>();
                for (var m : chatAgent.memory().getMessages(s.sessionId())) {
                    msgs.add(Map.of("role", m.role(), "content", m.content()));
                }
                out.add(Map.of(
                    "sessionId", s.sessionId(),
                    "createdAt", s.createdAt().toString(),
                    "lastActiveAt", s.lastActiveAt().toString(),
                    "messageCount", s.messageCount(),
                    "messages", msgs));
            }
            ctx.sendJson(200, Map.of("userId", userId, "sessions", out));
        }
    }

    /**
     * DELETE /api/chat/session - 清空会话
     */
    public static final class ClearSession implements RouteHandler {
        private final ChatAgent chatAgent;

        public ClearSession(@Inject ChatAgent chatAgent) {
            this.chatAgent = chatAgent;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            String sessionId = ctx.queryParam("sessionId").orElse("");
            if (sessionId.isBlank()) {
                // 未指定 sessionId 时按 userId 清空其当前会话
                String userId = ctx.queryParam("userId").orElse("default");
                sessionId = chatAgent.memory().sessionOfUser(userId);
                if (sessionId == null) {
                    ctx.sendJson(200, Map.of("success", true, "cleared", 0));
                    return;
                }
            }
            int count = chatAgent.memory().getMessages(sessionId).size();
            chatAgent.memory().clearSession(sessionId);
            ctx.sendJson(200, Map.of("success", true, "cleared", count));
        }
    }

    /**
     * 序列化ChatResponse为JSON
     */
    private static Map<String, Object> serializeResponse(ChatAgent.ChatResponse response) {
        return switch (response) {
            case ChatAgent.ChatResponse.TextResponse text -> Map.of(
                "type", "TEXT",
                "text", text.text()
            );
            case ChatAgent.ChatResponse.DiagnosisResponse diag -> Map.of(
                "type", "DIAGNOSIS",
                "text", diag.text(),
                "result", diag.result()
            );
            case ChatAgent.ChatResponse.DiagnosisStreamingResponse diagStream -> Map.of(
                "type", "DIAGNOSIS_STREAMING",
                "text", diagStream.text(),
                "code", diagStream.code(),
                "market", diagStream.market().name(),
                "streamUrl", diagStream.streamUrl()
            );
            case ChatAgent.ChatResponse.ProfileGuidanceResponse guidance -> Map.of(
                "type", "PROFILE_GUIDANCE",
                "text", guidance.text(),
                "guidance", guidance.guidance()
            );
            case ChatAgent.ChatResponse.RecommendationsResponse recs -> Map.of(
                "type", "RECOMMENDATIONS",
                "text", recs.text(),
                "recommendations", recs.recommendations()
            );
            case ChatAgent.ChatResponse.ErrorResponse error -> Map.of(
                "type", "ERROR",
                "text", error.text()
            );
        };
    }
}
