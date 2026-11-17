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
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** TUI 的独立问题请求必须走账户头，并正确读取/提交问题接口。 */
class TuiQuestionFlowTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void listPendingQuestionsSendsAccountHeaderAndParsesOptions() throws Exception {
        var account = new AtomicReference<String>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions/s1/questions", exchange -> {
            account.set(exchange.getRequestHeaders().getFirst("X-JJ-Account"));
            byte[] body = ("{\"sessionId\":\"s1\",\"questions\":["
                + "{\"questionId\":\"q1\",\"text\":\"选哪个？\",\"options\":[\"稳健\",\"进攻\"]},"
                + "{\"questionId\":\"q2\",\"text\":\"补充？\",\"options\":[]}]}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        var tui = new TuiMain(base(), "alice");
        var questions = tui.pendingQuestions("s1");

        assertEquals("alice", account.get());
        assertEquals(2, questions.size());
        assertEquals("q1", questions.get(0).questionId());
        assertEquals("选哪个？", questions.get(0).text());
        assertEquals(java.util.List.of("稳健", "进攻"), questions.get(0).options());
        assertFalse(questions.get(1).options().iterator().hasNext());
    }

    @Test
    void answerPostsFreeTextAndAccountHeader() throws Exception {
        var account = new AtomicReference<String>();
        var body = new AtomicReference<String>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions/s1/questions/q1/answer", exchange -> {
            account.set(exchange.getRequestHeaders().getFirst("X-JJ-Account"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = "{\"sessionId\":\"s1\",\"continued\":false}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        try (Terminal terminal = dumbTerminal()) {
            var tui = new TuiMain(base(), "alice");
            assertTrue(tui.answerQuestion(terminal, "s1", "q1", "稳健"));
        }
        assertEquals("alice", account.get());
        assertEquals("{\"answer\":\"稳健\",\"continue\":false}", body.get());
    }

    @Test
    void withdrawPostsToWithdrawEndpoint() throws Exception {
        var account = new AtomicReference<String>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions/s1/questions/q1/withdraw", exchange -> {
            account.set(exchange.getRequestHeaders().getFirst("X-JJ-Account"));
            byte[] out = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        try (Terminal terminal = dumbTerminal()) {
            var tui = new TuiMain(base(), "alice");
            assertTrue(tui.withdrawQuestion(terminal, "s1", "q1"));
        }
        assertEquals("alice", account.get());
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private Terminal dumbTerminal() throws Exception {
        return TerminalBuilder.builder()
            .dumb(true)
            .streams(InputStream.nullInputStream(), new ByteArrayOutputStream())
            .build();
    }
}
