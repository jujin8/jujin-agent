package com.jujin.agent.web.handler;

import com.jujin.agent.runtime.event.ChatStreamProtocol;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** chat/stream 的协议占位：先明确协商，不把未实现伪装成 200。 */
class ChatStreamHandlersTest {

    @Test
    void rejectsMissingProtocolVersion() throws Exception {
        var ctx = new Ctx(Map.of("Accept", "text/event-stream"));

        new ChatStreamHandlers.Stream().handle(ctx.proxy());

        assertEquals(426, ctx.status);
        assertEquals("PROTOCOL_VERSION_UNSUPPORTED",
            JsonUtils.parseObject(ctx.body).getString("code"));
    }

    @Test
    void rejectsNonSseAccept() throws Exception {
        var ctx = new Ctx(Map.of(
            ChatStreamProtocol.VERSION_HEADER, "1",
            "Accept", "application/json"));

        new ChatStreamHandlers.Stream().handle(ctx.proxy());

        assertEquals(406, ctx.status);
        assertEquals("NOT_ACCEPTABLE", JsonUtils.parseObject(ctx.body).getString("code"));
    }

    @Test
    void validHandshakeReturnsExplicitNotImplemented() throws Exception {
        var ctx = new Ctx(Map.of(
            ChatStreamProtocol.VERSION_HEADER, "1",
            "Accept", "text/event-stream"));

        new ChatStreamHandlers.Stream().handle(ctx.proxy());

        assertEquals(501, ctx.status);
        var json = JsonUtils.parseObject(ctx.body);
        assertEquals("NOT_IMPLEMENTED", json.getString("code"));
        assertEquals(1, json.getInt("protocol"));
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
