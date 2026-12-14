package com.jujin.agent.llm;

import com.jujin.agent.runtime.identity.LlmAccountContext;
import com.jujin.freeway.commons.json.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 账户路由：无覆盖完全走 baseline；有覆盖时请求打到账户网关、使用账户模型与 key。
 */
class LlmClientRouterTest {

    private record Stub(HttpServer server, AtomicInteger calls, AtomicReference<String> body,
                        AtomicReference<String> auth) implements AutoCloseable {
        String base() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"; }
        @Override public void close() { server.stop(0); }
    }

    private static Stub stub() throws Exception {
        var calls = new AtomicInteger();
        var body = new AtomicReference<String>("");
        var auth = new AtomicReference<String>("");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            calls.incrementAndGet();
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String response = """
                {"id":"stub","object":"chat.completion","created":0,"model":"stub",
                 "choices":[{"index":0,"finish_reason":"stop",
                   "message":{"role":"assistant","content":"{\\"ok\\":true}"}}],
                 "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                """;
            byte[] out = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
        });
        server.createContext("/v1/models", exchange -> {
            calls.incrementAndGet();
            byte[] out = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
        });
        server.start();
        return new Stub(server, calls, body, auth);
    }

    private static LlmClientDefault baseline(String baseUrl, String model) {
        return new LlmClientDefault("global-key", baseUrl, null, model, 512, false, 0,
            account -> account == null ? null : "acct-key");
    }

    @Test
    void accountEndpointRoutesCallsAndMetadata() throws Exception {
        try (var global = stub(); var account = stub()) {
            var endpoint = new AtomicReference<>(new LlmEndpoint(account.base(), null, "acct-model"));
            LlmSettingsSource settings = (accountId, tier) -> "alpha".equals(accountId)
                ? endpoint.get() : new LlmEndpoint(global.base(), null, "global-model");
            var router = new LlmClientRouter(LlmTier.FAST,
                baseline(global.base(), "global-model"), settings);

            assertEquals("global-model", router.modelId());
            assertEquals(global.base(), router.providerId());

            try (var ignored = LlmAccountContext.open("alpha")) {
                assertEquals("acct-model", router.modelId());
                assertEquals(account.base(), router.providerId());
                assertNotNull(router.chatStructured("system", "user"));
                assertEquals(1, account.calls.get());
                assertEquals(0, global.calls.get(), "有覆盖时绝不能打全局网关");
                assertTrue(account.body.get().contains("\"model\":\"acct-model\""),
                    account.body.get());
                assertEquals("Bearer acct-key", account.auth.get(),
                    "账户 key 解析必须随 router 的 sibling client 保留");

                assertEquals(1, router.cachedClientCount());
                router.chatStructured("system", "user");
                assertEquals(2, account.calls.get());
                assertEquals(1, router.cachedClientCount(), "同 endpoint 应复用客户端");

                assertNotNull(router.chatTurnResult(java.util.List.of(), java.util.List.of()));
                assertEquals(3, account.calls.get());

                assertEquals(LlmHealth.Status.READY, router.health().status());
                assertEquals(4, account.calls.get());

                endpoint.set(new LlmEndpoint(account.base(), null, "acct-model-2"));
                assertEquals("acct-model-2", router.modelId());
                router.chatStructured("system", "user");
                assertEquals(2, router.cachedClientCount(), "换模型应换客户端");
            }

            assertEquals("global-model", router.modelId());
            assertNotNull(router.chatStructured("system", "user"));
            assertEquals(1, global.calls.get(), "作用域关闭后回落 baseline");
        }
    }

    /**
     * 缓存满且都新鲜：本次调用用临时客户端，但**用完必须关闭**。
     * 旧实现直接 return，每次漏一个 HttpClient/连接池。
     */
    @Test
    void fullCacheUsesTransientClientAndClosesIt() {
        LlmSettingsSource settings = (accountId, tier) ->
            new LlmEndpoint("http://127.0.0.1:1/v1", null, "model-" + accountId);
        var router = new LlmClientRouter(LlmTier.FAST,
            baseline("http://127.0.0.1:1/v1", "global-model"), settings);

        for (int i = 0; i < 8; i++) {
            try (var ignored = LlmAccountContext.open("acct-" + i)) {
                assertEquals("model-acct-" + i, router.modelId());
            }
        }
        assertEquals(8, router.cachedClientCount());
        assertEquals(0, router.transientClosedCount(), "缓存未满时不应产生临时客户端");

        for (int i = 0; i < 3; i++) {
            try (var ignored = LlmAccountContext.open("overflow")) {
                assertEquals("model-overflow", router.modelId());
            }
        }
        assertEquals(8, router.cachedClientCount(), "缓存满后不再增长");
        assertEquals(3, router.transientClosedCount(), "临时客户端每次用完都要关闭");
    }

    @Test
    void noSettingsSourceUsesBaseline() {
        var baseline = baseline("https://global.example/v1", "global-model");
        var router = new LlmClientRouter(LlmTier.FAST, baseline, null);
        try (var ignored = LlmAccountContext.open("alpha")) {
            assertEquals("global-model", router.modelId());
            assertEquals("https://global.example/v1", router.providerId());
        }
    }

    @Test
    void equalEndpointUsesBaselineAndDoesNotCache() throws Exception {
        try (var global = stub()) {
            var baseline = baseline(global.base(), "global-model");
            LlmSettingsSource settings = (accountId, tier) ->
                new LlmEndpoint(global.base(), null, "global-model");
            var router = new LlmClientRouter(LlmTier.FAST, baseline, settings);
            try (var ignored = LlmAccountContext.open("alpha")) {
                assertEquals(0, router.cachedClientCount());
                assertNotNull(router.chatStructured("s", "u"));
                assertEquals(0, router.cachedClientCount(), "与 baseline 相同不应建 sibling");
                assertEquals(1, global.calls.get());
            }
        }
    }

    @Test
    void badSettingsFallsBackToBaseline() {
        var baseline = baseline("https://global.example/v1", "global-model");
        LlmSettingsSource broken = (accountId, tier) -> {
            throw new IllegalStateException("db down");
        };
        var router = new LlmClientRouter(LlmTier.FAST, baseline, broken);
        try (var ignored = LlmAccountContext.open("alpha")) {
            assertEquals("global-model", router.modelId());
        }
    }


}
