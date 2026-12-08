package com.jujin.agent.http.handler;

import com.jujin.agent.runtime.event.ChatStreamProtocol;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** chat/stream 的入口校验：协议/媒体类型错误必须是非 SSE 的普通 JSON。 */
class ChatStreamHandlersTest {

    private static ChatStreamHandlers.Stream handler() {
        return new ChatStreamHandlers.Stream(null, null, null);
    }

    @Test
    void rejectsMissingProtocolVersion() throws Exception {
        var ctx = new Ctx(Map.of("Accept", "text/event-stream"));

        handler().handle(ctx.proxy());

        assertEquals(426, ctx.status);
        assertEquals("PROTOCOL_VERSION_UNSUPPORTED",
            JsonUtils.parseObject(ctx.body).getString("code"));
    }

    @Test
    void rejectsNonSseAccept() throws Exception {
        var ctx = new Ctx(Map.of(
            ChatStreamProtocol.VERSION_HEADER, "1",
            "Content-Type", "application/json",
            "Accept", "application/json"));

        handler().handle(ctx.proxy());

        assertEquals(406, ctx.status);
        assertEquals("NOT_ACCEPTABLE", JsonUtils.parseObject(ctx.body).getString("code"));
    }

    @Test
    void rejectsNonJsonBody() throws Exception {
        var ctx = new Ctx(Map.of(
            ChatStreamProtocol.VERSION_HEADER, "1",
            "Accept", "text/event-stream"));

        handler().handle(ctx.proxy());

        assertEquals(415, ctx.status);
        assertEquals("UNSUPPORTED_MEDIA_TYPE", JsonUtils.parseObject(ctx.body).getString("code"));
    }

    private static final class Ctx {
        private final Map<String, String> headers;
        private int status;
        private String body;

        Ctx(Map<String, String> headers) {
            this.headers = headers;
        }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "header" -> Optional.ofNullable(headers.get((String) a[0]));
                    case "sendJson" -> {
                        status = (Integer) a[0];
                        body = JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "toString" -> "Ctx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }
}
