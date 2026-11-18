package com.jujin.agent.cli;

import com.sun.net.httpserver.HttpServer;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** `/rewind` 的关键安全语义：确认前绝不发请求。 */
class TuiRewindTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void rewindDoesNotPostBeforeConfirmationAndSendsAfter() throws Exception {
        var calls = new AtomicInteger();
        var body = new AtomicReference<String>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions/s1/rewind", exchange -> {
            calls.incrementAndGet();
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        var out = new ByteArrayOutputStream();
        try (Terminal t = TerminalBuilder.builder()
                .dumb(true).streams(InputStream.nullInputStream(), out).build()) {
            var tui = new TuiMain(base(), "alice", "s1");
            var prompted = new AtomicReference<String>();
            tui.rewind(t, "t_abc123 重新分析", prompt -> {
                prompted.set(prompt);
                return false;
            });
            assertEquals(0, calls.get(), "取消确认时不能发 rewind 请求");
            assertTrue(prompted.get().contains("确认回退"), prompted.get());

            tui.rewind(t, "t_abc123 重新分析", prompt -> true);
            tui.rewind(t, "t_abc123 重新分析", prompt -> true);
        }
        assertEquals(2, calls.get());
        assertTrue(body.get().contains("\"throughTurnId\":\"t_abc123\""), body.get());
        assertTrue(body.get().contains("\"reason\":\"重新分析\""), body.get());
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
}
