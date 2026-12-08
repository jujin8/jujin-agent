package com.jujin.agent.http.handler;

import com.jujin.agent.runtime.event.ChatStreamProtocol;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** chat/stream 的请求体/会话/能力开关校验，全部发生在启动流之前。 */
class ChatStreamValidationTest {

    private static final Map<String, String> BASE = Map.of(
        ChatStreamProtocol.VERSION_HEADER, "1",
        "Accept", "text/event-stream",
        "Content-Type", "application/json");

    private static final class Ctx {
        final Map<String, String> headers = new java.util.HashMap<>(BASE);
        final Map<String, Object> body;
        int status;
        String json;

        Ctx(Map<String, Object> body) { this.body = body; }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "header" -> Optional.ofNullable(headers.get((String) a[0]));
                    case "bodyAsJson" -> body;
                    case "sendJson" -> {
                        status = (Integer) a[0];
                        json = JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "toString" -> "Ctx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }

    private static Ctx reject(Map<String, Object> body) throws Exception {
        var ctx = new Ctx(body);
        new ChatStreamHandlers.Stream(null, null, null).handle(ctx.proxy());
        return ctx;
    }

    private static String code(Ctx ctx) {
        return JsonUtils.parseObject(ctx.json).getString("code");
    }

    @Test
    void rejectsMissingOrBlankOrTooLongMessage() throws Exception {
        assertEquals("INVALID_REQUEST", code(reject(Map.of())));
        assertEquals("INVALID_REQUEST", code(reject(Map.of("message", " "))));
        assertEquals("MESSAGE_TOO_LONG", code(reject(Map.of("message", "x".repeat(32_001)))));
    }

    @Test
    void rejectsAccountInBodyAndAttachments() throws Exception {
        assertEquals("ACCOUNT_IN_BODY", code(reject(Map.of("message", "hi", "accountId", "a"))));
        assertEquals("ACCOUNT_IN_BODY", code(reject(Map.of("message", "hi", "userId", "u"))));
        assertEquals("UNSUPPORTED_ATTACHMENTS",
            code(reject(Map.of("message", "hi", "attachments", List.of("file")))));
    }

    @Test
    void rejectsUnsupportedOptions() throws Exception {
        assertEquals("INVALID_REQUEST",
            code(reject(Map.of("message", "hi", "options", "bad"))));
        assertEquals("UNSUPPORTED_OPTION",
            code(reject(Map.of("message", "hi", "options", Map.of("hitl", true)))));
        assertEquals("UNSUPPORTED_OPTION",
            code(reject(Map.of("message", "hi", "options", Map.of("thinking", true)))));
        assertEquals("UNSUPPORTED_OPTION",
            code(reject(Map.of("message", "hi", "options", Map.of("search", true)))));
        assertEquals("UNSUPPORTED_OPTION",
            code(reject(Map.of("message", "hi", "options", Map.of("model", "deep")))));
    }

    @Test
    void rejectsInvalidSessionId() throws Exception {
        assertEquals("INVALID_REQUEST",
            code(reject(Map.of("message", "hi", "sessionId", "bad id!"))));
    }

    @Test
    void rejectsNullJsonBody() throws Exception {
        var ctx = new Ctx(null);
        new ChatStreamHandlers.Stream(null, null, null).handle(ctx.proxy());
        assertEquals(400, ctx.status);
        assertEquals("INVALID_REQUEST", code(ctx));
    }
}
