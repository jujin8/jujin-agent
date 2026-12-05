package com.jujin.agent.assess.llm;

import com.jujin.agent.assess.runtime.LlmAgentModel;
import com.jujin.agent.runtime.core.AgentMessage;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class LlmStreamFailureTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private LlmClientDefault client(int status, String body) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        return new LlmClientDefault("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512);
    }

    @Test
    void streamAndNonStreamHttpErrorsHaveSameTypedStatus() throws Exception {
        var client = client(401, "{\"error\":\"bad key\"}");
        var messages = List.<Map<String, Object>>of(Map.of("role", "user", "content", "hi"));

        var stream = assertThrows(LlmApiException.class,
            () -> client.chatTurnStream(messages, List.of(), d -> { }));
        var plain = assertThrows(LlmApiException.class,
            () -> client.chatTurnResult(messages, List.of()));

        assertEquals(LlmApiException.Kind.HTTP, stream.kind());
        assertEquals(401, stream.status());
        assertFalse(stream.retryable());
        assertEquals(stream.kind(), plain.kind());
        assertEquals(stream.status(), plain.status());
        assertEquals(stream.retryable(), plain.retryable());
    }

    @Test
    void streamEndingBeforeFinishIsInterruptedNotSuccessfulReply() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("data: {\"choices\":[{\"delta\":{\"content\":\"半截\"}}]}\n\n")
                    .getBytes(StandardCharsets.UTF_8));
                out.flush();
                // 不写 finish_reason / [DONE]，直接关闭
            } catch (Exception ignored) { }
        });
        server.start();
        var client = new LlmClientDefault("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512);

        var e = assertThrows(LlmApiException.class, () -> client.chatTurnStream(
            List.of(Map.of("role", "user", "content", "hi")), List.of(), d -> { }));
        assertEquals(LlmApiException.Kind.INTERRUPTED, e.kind());
    }

    @Test
    void streamBodyTimeoutIsNetworkNotHanging() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("data: {\"choices\":[{\"delta\":{\"content\":\"开始\"}}]}\n\n")
                    .getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(3_000);
            } catch (Exception ignored) { }
        });
        server.start();
        var client = LlmClientDefault.withDeadlineSeconds("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512, 1);

        assertTimeoutPreemptively(java.time.Duration.ofSeconds(8), () -> {
            var e = assertThrows(LlmApiException.class, () -> client.chatTurnStream(
                List.of(Map.of("role", "user", "content", "hi")), List.of(), d -> { }));
            assertEquals(LlmApiException.Kind.NETWORK, e.kind());
        });
    }

    @Test
    void jsonResponseToStreamIsUnsupportedAndFallsBackToPlain() throws Exception {
        var streams = new AtomicInteger();
        var plains = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean stream = body.contains("\"stream\":true");
            if (stream) streams.incrementAndGet(); else plains.incrementAndGet();
            byte[] bytes = ("{\"choices\":[{\"finish_reason\":\"stop\","
                + "\"message\":{\"content\":\"普通响应\"}}]}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        var client = new LlmClientDefault("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512);

        var direct = assertThrows(LlmApiException.class, () -> client.chatTurnStream(
            List.of(Map.of("role", "user", "content", "hi")), List.of(), d -> { }));
        assertEquals(LlmApiException.Kind.STREAM, direct.kind());

        var reply = new LlmAgentModel(client, "s", d -> { })
            .next(List.of(AgentMessage.user("hi")), List.of());
        assertEquals("普通响应", reply.text());
        assertEquals(2, streams.get(), "直接探测一次 + AgentModel 流式尝试一次");
        assertEquals(1, plains.get(), "流式被识别为不支持后只重问一次非流式");
    }

    @Test
    void nonStreamMissingFinishReasonIsProtocolError() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] bytes = ("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        var client = new LlmClientDefault("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512);
        var e = assertThrows(LlmApiException.class, () -> client.chatTurnResult(
            List.of(Map.of("role", "user", "content", "hi")), List.of()));
        assertEquals(LlmApiException.Kind.PROTOCOL, e.kind());
    }

    @Test
    void streamDoneWithoutFinishReasonIsProtocolError() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) { }
        });
        server.start();
        var client = new LlmClientDefault("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512);
        var e = assertThrows(LlmApiException.class, () -> client.chatTurnStream(
            List.of(Map.of("role", "user", "content", "hi")), List.of(), d -> { }));
        assertEquals(LlmApiException.Kind.PROTOCOL, e.kind());
    }

    @Test
    void streamNetworkFailureFallsBackToRetryingNonStream() throws Exception {
        var plainCalls = new AtomicInteger();
        LlmClient client = new LlmClient() {
            @Override public com.jujin.freeway.commons.json.JsonObject chatStructured(String s, String u) {
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{}");
            }
            @Override public com.jujin.freeway.commons.json.JsonObject chatTurn(
                    List<Map<String, Object>> m, List<Tool> t) {
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{\"content\":\"回退成功\"}");
            }
            @Override public LlmTurnResult chatTurnResult(
                    List<Map<String, Object>> m, List<Tool> t) {
                plainCalls.incrementAndGet();
                return new LlmTurnResult(
                    com.jujin.freeway.commons.json.JsonUtils.parseObject("{\"content\":\"回退成功\"}"),
                    "stop",
                    com.jujin.freeway.commons.json.JsonUtils.parseObject(
                        "{\"prompt_tokens\":7,\"completion_tokens\":2}"));
            }
            @Override public com.jujin.agent.runtime.core.AgentReply chatTurnStream(
                    List<Map<String, Object>> m, List<Tool> t,
                    java.util.function.Consumer<String> onContentDelta) throws java.io.IOException {
                throw LlmApiException.network("网络断开", null);
            }
        };

        var reply = new LlmAgentModel(client, "s", d -> { })
            .next(List.of(AgentMessage.user("hi")), List.of());
        assertEquals("回退成功", reply.text());
        assertEquals(com.jujin.agent.runtime.core.ModelStopReason.END_TURN,
            reply.modelStopReason(), "回退后的 AgentReply 必须使用非流式最终响应的停因");
        assertEquals(7, reply.usage().inputTokens());
        assertEquals(2, reply.usage().outputTokens());
        assertEquals(1, plainCalls.get(), "流式网络失败应在未吐字时回退一次非流式");
    }

    @Test
    void streamRetryableHttpErrorFallsBackToNonStream() throws Exception {
        var plainCalls = new AtomicInteger();
        LlmClient client = new LlmClient() {
            @Override public com.jujin.freeway.commons.json.JsonObject chatStructured(String s, String u) {
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{}");
            }
            @Override public com.jujin.freeway.commons.json.JsonObject chatTurn(
                    List<Map<String, Object>> m, List<Tool> t) {
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{\"content\":\"回退成功\"}");
            }
            @Override public LlmTurnResult chatTurnResult(
                    List<Map<String, Object>> m, List<Tool> t) {
                plainCalls.incrementAndGet();
                return new LlmTurnResult(
                    com.jujin.freeway.commons.json.JsonUtils.parseObject("{\"content\":\"回退成功\"}"),
                    "stop", null);
            }
            @Override public com.jujin.agent.runtime.core.AgentReply chatTurnStream(
                    List<Map<String, Object>> m, List<Tool> t,
                    java.util.function.Consumer<String> onContentDelta) throws java.io.IOException {
                throw LlmApiException.http(503, "busy");
            }
        };

        var reply = new LlmAgentModel(client, "s", d -> { })
            .next(List.of(AgentMessage.user("hi")), List.of());
        assertEquals("回退成功", reply.text());
        assertEquals(1, plainCalls.get());
    }

    @Test
    void streamAuthErrorDoesNotFallbackToNonStream() throws Exception {
        var plainCalls = new AtomicInteger();
        LlmClient client = new LlmClient() {
            @Override public com.jujin.freeway.commons.json.JsonObject chatStructured(String s, String u) {
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{}");
            }
            @Override public com.jujin.freeway.commons.json.JsonObject chatTurn(
                    List<Map<String, Object>> m, List<Tool> t) {
                plainCalls.incrementAndGet();
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{\"content\":\"不该走这里\"}");
            }
            @Override public com.jujin.agent.runtime.core.AgentReply chatTurnStream(
                    List<Map<String, Object>> m, List<Tool> t,
                    java.util.function.Consumer<String> onContentDelta) throws java.io.IOException {
                throw LlmApiException.http(401, "bad key");
            }
        };

        var e = assertThrows(LlmApiException.class,
            () -> new LlmAgentModel(client, "s", d -> { })
                .next(List.of(AgentMessage.user("hi")), List.of()));
        assertEquals(401, e.status());
        assertEquals(0, plainCalls.get(), "鉴权错误不能通过回退重问一次");
    }

    @Test
    void nonStreamThreadInterruptionIsTypedInterrupted() throws Exception {
        var arrived = new java.util.concurrent.CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/v1/chat/completions", exchange -> {
            arrived.countDown();
            try { Thread.sleep(5_000); } catch (InterruptedException ignored) { }
            exchange.close();
        });
        server.start();
        var client = LlmClientDefault.withDeadlineSeconds("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512, 2);

        var error = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var thread = new Thread(() -> {
            try {
                client.chatStructured("s", "u");
            } catch (Throwable e) {
                error.set(e);
            }
        });
        thread.start();
        assertTrue(arrived.await(2, java.util.concurrent.TimeUnit.SECONDS));
        thread.interrupt();
        thread.join(5_000);
        assertFalse(thread.isAlive(), "中断后调用必须在有限时间内返回");
        assertInstanceOf(LlmApiException.class, error.get());
        assertEquals(LlmApiException.Kind.INTERRUPTED,
            ((LlmApiException) error.get()).kind());
    }

    @Test
    void emptyStreamBeforePayloadIsNetworkAndFallsBack() throws Exception {
        var streams = new AtomicInteger();
        var plains = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean stream = body.contains("\"stream\":true");
            if (stream) {
                streams.incrementAndGet();
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().close();   // 200 + 空流：首帧前就断了
            } else {
                plains.incrementAndGet();
                byte[] bytes = ("{\"choices\":[{\"finish_reason\":\"stop\","
                    + "\"message\":{\"content\":\"回退成功\"}}]}")
                    .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) { out.write(bytes); }
            }
        });
        server.start();
        var client = new LlmClientDefault("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512);

        var direct = assertThrows(LlmApiException.class, () -> client.chatTurnStream(
            List.of(Map.of("role", "user", "content", "hi")), List.of(), d -> { }));
        assertEquals(LlmApiException.Kind.NETWORK, direct.kind(),
            "空流没有可重放内容，应按连接级失败处理而不是已吐字后中断");

        var reply = new LlmAgentModel(client, "s", d -> { })
            .next(List.of(AgentMessage.user("hi")), List.of());
        assertEquals("回退成功", reply.text());
        assertEquals(1, plains.get());
        assertEquals(2, streams.get(), "直接探测一次 + AgentModel 流式尝试一次");
    }

    @Test
    void malformedToolCallsShapeIsProtocolOnBothPaths() throws Exception {
        var streams = new AtomicInteger();
        var plains = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/v1/chat/completions", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(),
                StandardCharsets.UTF_8);
            if (request.contains("\"stream\":true")) {
                streams.incrementAndGet();
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(("data: {\"choices\":[{\"delta\":{\"tool_calls\":{}}}]}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                    out.write(("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                    out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                }
            } else {
                plains.incrementAndGet();
                byte[] bytes = ("{\"choices\":[{\"finish_reason\":\"tool_calls\","
                    + "\"message\":{\"content\":\"\",\"tool_calls\":{}}}]}")
                    .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) { out.write(bytes); }
            }
        });
        server.start();
        var client = new LlmClientDefault("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512);

        var direct = assertThrows(LlmApiException.class, () -> client.chatTurnStream(
            List.of(Map.of("role", "user", "content", "hi")), List.of(), d -> { }));
        assertEquals(LlmApiException.Kind.PROTOCOL, direct.kind());

        var streamed = assertThrows(LlmApiException.class,
            () -> new LlmAgentModel(client, "s", d -> { })
                .next(List.of(AgentMessage.user("hi")), List.of()));
        assertEquals(LlmApiException.Kind.PROTOCOL, streamed.kind());
        assertEquals(0, plains.get(), "协议错误不能通过回退非流式重问一次");

        var plain = assertThrows(LlmApiException.class,
            () -> new LlmAgentModel(client, "s")
                .next(List.of(AgentMessage.user("hi")), List.of()));
        assertEquals(LlmApiException.Kind.PROTOCOL, plain.kind());
        assertEquals(1, plains.get());
        assertEquals(2, streams.get());
    }

    @Test
    void streamThreadInterruptionIsTypedInterrupted() throws Exception {
        var deltaSeen = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("data: {\"choices\":[{\"delta\":{\"content\":\"开始\"}}]}\n\n")
                    .getBytes(StandardCharsets.UTF_8));
                out.flush();
                // 持续发 keep-alive，让被中断的读循环有机会走到行间检查点
                for (int i = 0; i < 100; i++) {
                    out.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    Thread.sleep(30);
                }
            } catch (Exception ignored) { }
        });
        server.start();
        var client = new LlmClientDefault("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512);

        var error = new AtomicReference<Throwable>();
        var thread = new Thread(() -> {
            try {
                client.chatTurnStream(
                    List.of(Map.of("role", "user", "content", "hi")), List.of(),
                    d -> deltaSeen.countDown());
            } catch (Throwable e) {
                error.set(e);
            }
        });
        thread.start();
        assertTrue(deltaSeen.await(2, TimeUnit.SECONDS), "应收到首个增量");
        thread.interrupt();
        thread.join(5_000);
        assertFalse(thread.isAlive(), "中断后流式调用必须在有限时间内返回");
        assertInstanceOf(LlmApiException.class, error.get());
        assertEquals(LlmApiException.Kind.INTERRUPTED,
            ((LlmApiException) error.get()).kind());
    }

    @Test
    void streamConsumerFailureAfterContentIsInterrupted() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("data: {\"choices\":[{\"delta\":{\"content\":\"半截\"}}]}\n\n")
                    .getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(2_000);
            } catch (Exception ignored) { }
        });
        server.start();
        var client = new LlmClientDefault("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512);

        var e = assertThrows(LlmApiException.class, () -> client.chatTurnStream(
            List.of(Map.of("role", "user", "content", "hi")), List.of(),
            d -> { throw new IllegalStateException("客户端断开"); }));
        assertEquals(LlmApiException.Kind.INTERRUPTED, e.kind());
    }

    @Test
    void streamTailFailureAfterFinishKeepsCompleteReply() throws Exception {
        var frameSeen = new CountDownLatch(1);
        try (var socket = new ServerSocket(0)) {
            var serverThread = Thread.ofVirtual().start(() -> {
                try (Socket client = socket.accept()) {
                    byte[] body = ("data: {\"choices\":[{\"delta\":{\"content\":\"完成\"},"
                        + "\"finish_reason\":\"stop\"}]}\n\n").getBytes(StandardCharsets.UTF_8);
                    // 故意声明比实际更长的 Content-Length：finish_reason 已到、尾部断了
                    String head = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: text/event-stream\r\n"
                        + "Content-Length: " + (body.length + 1024) + "\r\n"
                        + "Connection: close\r\n\r\n";
                    client.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
                    client.getOutputStream().write(body);
                    client.getOutputStream().flush();
                    // 等客户端真正读到并回调，确保 body 错误发生在读尾部时，
                    // 而不是在 sendAsync 阶段就把请求判失败。
                    frameSeen.await(2, TimeUnit.SECONDS);
                } catch (Exception ignored) { }
            });
            var client = new LlmClientDefault("k",
                "http://127.0.0.1:" + socket.getLocalPort() + "/v1", "stub", 512);

            var reply = client.chatTurnStream(
                List.of(Map.of("role", "user", "content", "hi")), List.of(),
                d -> frameSeen.countDown());
            assertEquals("完成", reply.text());
            assertEquals(com.jujin.agent.runtime.core.ModelStopReason.END_TURN,
                reply.modelStopReason(), "finish_reason 已到就不能把完整响应当成断流");
            serverThread.join(1_000);
        }
    }

    @Test
    void nonStreamTurnThreadInterruptionIsTypedInterrupted() throws Exception {
        var arrived = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/v1/chat/completions", exchange -> {
            arrived.countDown();
            try { Thread.sleep(5_000); } catch (InterruptedException ignored) { }
            exchange.close();
        });
        server.start();
        var client = LlmClientDefault.withDeadlineSeconds("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512, 2);

        var error = new AtomicReference<Throwable>();
        var thread = new Thread(() -> {
            try {
                client.chatTurnResult(
                    List.of(Map.of("role", "user", "content", "hi")), List.of());
            } catch (Throwable e) {
                error.set(e);
            }
        });
        thread.start();
        assertTrue(arrived.await(2, TimeUnit.SECONDS));
        thread.interrupt();
        thread.join(5_000);
        assertFalse(thread.isAlive(), "中断后 Agent 回合必须在有限时间内返回");
        assertInstanceOf(LlmApiException.class, error.get());
        assertEquals(LlmApiException.Kind.INTERRUPTED,
            ((LlmApiException) error.get()).kind());
        assertFalse(((LlmApiException) error.get()).retryable(),
            "取消不是可重试的网络故障");
    }

    @Test
    void streamFailureAfterContentDoesNotFallbackOrReturnPartialReply() throws Exception {
        var plainCalls = new AtomicInteger();
        LlmClient client = new LlmClient() {
            @Override public com.jujin.freeway.commons.json.JsonObject chatStructured(String s, String u) {
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{}");
            }
            @Override public com.jujin.freeway.commons.json.JsonObject chatTurn(
                    List<Map<String, Object>> m, List<Tool> t) {
                plainCalls.incrementAndGet();
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{\"content\":\"不该重来\"}");
            }
            @Override public com.jujin.agent.runtime.core.AgentReply chatTurnStream(
                    List<Map<String, Object>> m, List<Tool> t,
                    java.util.function.Consumer<String> onContentDelta) throws java.io.IOException {
                onContentDelta.accept("半截");
                throw LlmApiException.interrupted("吐字后断开", null);
            }
        };

        var e = assertThrows(LlmApiException.class,
            () -> new LlmAgentModel(client, "s", d -> { })
                .next(List.of(AgentMessage.user("hi")), List.of()));
        assertEquals(LlmApiException.Kind.INTERRUPTED, e.kind());
        assertEquals(0, plainCalls.get(), "已吐字后失败不能回退重问，否则同一段正文会发两遍");
    }

    @Test
    void interruptedStreamDoesNotFallbackToNonStream() throws Exception {
        var plainCalls = new AtomicInteger();
        LlmClient client = new LlmClient() {
            @Override public com.jujin.freeway.commons.json.JsonObject chatStructured(String s, String u) {
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{}");
            }
            @Override public com.jujin.freeway.commons.json.JsonObject chatTurn(
                    List<Map<String, Object>> m, List<Tool> t) {
                plainCalls.incrementAndGet();
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{\"content\":\"不该走这里\"}");
            }
            @Override public com.jujin.agent.runtime.core.AgentReply chatTurnStream(
                    List<Map<String, Object>> m, List<Tool> t,
                    java.util.function.Consumer<String> onContentDelta) throws java.io.IOException {
                throw LlmApiException.interrupted("流被中断", null);
            }
        };

        var e = assertThrows(LlmApiException.class,
            () -> new LlmAgentModel(client, "s", d -> { })
                .next(List.of(AgentMessage.user("hi")), List.of()));
        assertEquals(LlmApiException.Kind.INTERRUPTED, e.kind());
        assertEquals(0, plainCalls.get(), "中断不能被当成“网关不支持 SSE”再次请求");
    }
}
