package com.jujin.agent.cli;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** TUI --account 必须同样作用于 SSE，而不只是报告类 GET。 */
class SessionEventClientHeaderTest {

    @Test
    void accountHeaderIsSentOnEventStream() throws Exception {
        var seen = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions/s-1/events", exchange -> {
            seen.set(exchange.getRequestHeaders().getFirst("X-JJ-Account"));
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var body = "data: {\"v\":1,\"seq\":1,\"type\":\"turn_state\","
                + "\"at\":1,\"data\":{\"state\":\"IDLE\"}}\n\n";
            exchange.getResponseBody().write(body.getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        try {
            var client = new SessionEventClient("http://127.0.0.1:" + server.getAddress().getPort());
            client.stream("alice", "s-1",
                new SessionEventClient.Options(0, 0, 0, seq -> { }, () -> false),
                frame -> { });
        } finally {
            server.stop(0);
        }
        assertEquals("alice", seen.get());
    }
}
