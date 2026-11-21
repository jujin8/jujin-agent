package com.jujin.agent.assess.llm;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SetupLlmTesterTest {

    private record Stub(HttpServer server, AtomicInteger chatCalls) implements AutoCloseable {
        String base() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"; }
        @Override public void close() { server.stop(0); }
    }

    private static void json(com.sun.net.httpserver.HttpExchange ex, int code, String body)
            throws java.io.IOException {
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, out.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(out); }
    }

    private static Stub stub(int modelsStatus, int chatStatus, String chatBody) throws Exception {
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", ex -> json(ex, modelsStatus, "{}"));
        server.createContext("/v1/chat/completions", ex -> {
            calls.incrementAndGet();
            json(ex, chatStatus, chatBody);
        });
        server.start();
        return new Stub(server, calls);
    }

    @Test
    void completionWithEmptyContentStillMeansTheGatewayWorks() throws Exception {
        try (var stub = stub(200, 200, """
            {"choices":[{"index":0,"finish_reason":"length",
              "message":{"role":"assistant","content":""}}]}
            """)) {
            var result = new SetupLlmTester().test("local", stub.base(), "key-123",
                "fast-1", "deep-1");

            assertTrue(result.ok(), result.toString());
            assertEquals(2, result.checks().size());
            assertTrue(result.checks().stream().allMatch(c -> c.ok()));
            assertEquals("length", result.checks().get(0).finishReason());
            assertFalse(result.toString().contains("key-123"));
        }
    }

    @Test
    void models404FallsBackToChat() throws Exception {
        try (var stub = stub(404, 200, """
            {"choices":[{"index":0,"finish_reason":"stop",
              "message":{"role":"assistant","content":"ok"}}]}
            """)) {
            var result = new SetupLlmTester().test("local", stub.base(), "key-123",
                "fast-1", "deep-1");

            assertTrue(result.ok(), result.toString());
            assertEquals(2, stub.chatCalls().get(), "/models 不支持时两档都要继续测 chat");
        }
    }

    @Test
    void invalidKeyStopsBeforeChatAndSkipsDeep() throws Exception {
        try (var stub = stub(401, 200, "{}")) {
            var result = new SetupLlmTester().test("local", stub.base(), "key-123",
                "fast-1", "deep-1");

            assertFalse(result.ok());
            assertEquals("invalid_key", result.checks().get(0).errorKind());
            assertEquals("skipped", result.checks().get(1).errorKind());
            assertEquals(0, stub.chatCalls().get());
        }
    }

    @Test
    void emptyChoicesIsNotAUsableCompletion() throws Exception {
        try (var stub = stub(200, 200, "{\"choices\":[]}")) {
            var result = new SetupLlmTester().test("local", stub.base(), "key-123",
                "fast-1", "fast-1");

            assertFalse(result.ok());
            assertEquals("bad_response", result.checks().get(0).errorKind());
        }
    }

    @Test
    void urlPolicyAllowsLocalGatewayButRejectsMetadata() {
        SetupLlmTester.validateUrl("http://127.0.0.1:11434/v1");
        assertThrows(IllegalArgumentException.class,
            () -> SetupLlmTester.validateUrl("http://169.254.169.254/latest"));
        assertThrows(IllegalArgumentException.class,
            () -> SetupLlmTester.validateUrl("http://metadata.google.internal/v1"));
        assertThrows(IllegalArgumentException.class,
            () -> SetupLlmTester.validateUrl("file:///etc/passwd"));
    }
}
