package com.jujin.bff;

import com.jujin.bff.http.BffApplication;
import com.jujin.bff.security.BffJwt;
import com.jujin.bff.storage.postgres.BffPostgresBillStore;
import com.jujin.bff.storage.postgres.BffPostgresWalletStore;
import com.jujin.bff.model.BffBill;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BffProxyTest {

    private static final String USER_SECRET = "u".repeat(32);
    private static final String AGENT_SECRET = "a".repeat(32);

    @TempDir Path dir;

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    private BffApplication.Config config(String cloudBase, int rateLimit) {
        return new BffApplication.Config(cloudBase, USER_SECRET, "jujin-users", "jujin-bff",
            AGENT_SECRET, "jujin-bff", "jujin-agent", rateLimit, Duration.ofSeconds(10), 900, 3600, 120,
            "", "", 0,
            300, 24, new java.math.BigDecimal("10.00"), "", "",
            BffTestPg.url(), BffTestPg.user(), BffTestPg.password(), 0);
    }

    private static String userToken(String account, String user) {
        return BffJwt.mint(USER_SECRET, "jujin-users", "jujin-bff", user, account,
            "req-1", Instant.now(), 60);
    }

    @Test
    void healthIsPublicAndStable() throws Exception {
        var bff = BffApplication.start(0, config("http://127.0.0.1:1", 120));
        try {
            var response = get(bff.getAddress().getPort(), "/healthz", null);
            assertEquals(200, response.statusCode());
            assertEquals(BffApplication.HEALTH_JSON, response.body());

            var ready = get(bff.getAddress().getPort(), "/readyz", null);
            assertEquals(200, ready.statusCode(), ready.body());
            assertTrue(ready.body().contains("\"status\":\"ready\""), ready.body());

            var meta = get(bff.getAddress().getPort(), "/meta", null);
            assertEquals(200, meta.statusCode(), meta.body());
            assertTrue(meta.body().contains("\"host\":\"cloud\""), meta.body());
            assertTrue(meta.body().contains("\"apiBase\":\"/bff/v1\""), meta.body());
            assertTrue(meta.body().contains("\"mode\":\"bearer\""), meta.body());
            assertTrue(meta.headers().firstValue("X-Request-Id").isPresent(),
                "所有响应都带 X-Request-Id 供日志关联");
        } finally { bff.stop(0); }
    }

    @Test
    void requestIdIsEchoedOnlyWhenSafe() throws Exception {
        var bff = BffApplication.start(0, config("http://127.0.0.1:1", 120));
        try {
            var base = "http://127.0.0.1:" + bff.getAddress().getPort();
            var client = HttpClient.newHttpClient();
            var ok = client.send(HttpRequest.newBuilder(URI.create(base + "/healthz"))
                .header("X-Request-Id", "req-abc_1.2").GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals("req-abc_1.2", ok.headers().firstValue("X-Request-Id").orElse(""));

            var bad = client.send(HttpRequest.newBuilder(URI.create(base + "/healthz"))
                .header("X-Request-Id", "bad id with spaces").GET().build(),
                HttpResponse.BodyHandlers.ofString());
            String assigned = bad.headers().firstValue("X-Request-Id").orElse("");
            assertFalse(assigned.isBlank());
            assertNotEquals("bad id with spaces", assigned);
        } finally { bff.stop(0); }
    }

    @Test
    void externalRouteRequiresSignedUserToken() throws Exception {
        var bff = BffApplication.start(0, config("http://127.0.0.1:1", 120));
        try {
            var response = get(bff.getAddress().getPort(), "/bff/v1/data/stats", null);
            assertEquals(401, response.statusCode());
            assertTrue(response.body().contains("unauthenticated"));
            assertTrue(response.body().contains("\"code\":\"UNAUTHENTICATED\""), response.body());

            var invalid = get(bff.getAddress().getPort(), "/bff/v1/data/stats", "not-a-jwt");
            assertEquals(401, invalid.statusCode());
        } finally { bff.stop(0); }
    }

    @Test
    void proxiesWithFreshInternalJwtAndDoesNotTrustSubjectHeader() throws Exception {
        var seenAuth = new AtomicReference<String>();
        var seenSubject = new AtomicReference<String>();
        var cloud = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cloud.createContext("/internal/v1/data/stats", exchange -> {
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            seenSubject.set(exchange.getRequestHeaders().getFirst("X-BFF-Subject"));
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        cloud.start();
        var bff = BffApplication.start(0, config(
            "http://127.0.0.1:" + cloud.getAddress().getPort(), 120));
        try {
            var response = get(bff.getAddress().getPort(), "/bff/v1/data/stats", userToken("acct-1", "user-1"));
            assertEquals(200, response.statusCode());
            assertEquals("{\"ok\":true}", response.body());
            assertTrue(seenAuth.get().startsWith("Bearer "), seenAuth.get());
            var internal = seenAuth.get().substring(7);
            var claims = BffJwt.verify(internal, AGENT_SECRET, "jujin-bff", "jujin-agent");
            assertEquals("acct-1", claims.accountId());
            assertEquals("user-1", claims.userId());
            assertNull(seenSubject.get(), "外部 X-BFF-Subject 不得被信任或转发");
        } finally {
            bff.stop(0);
            cloud.stop(0);
        }
    }

    @Test
    void streamsSseBeforeUpstreamCompletes() throws Exception {
        var finished = new AtomicBoolean(false);
        var cloud = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cloud.createContext("/internal/v1/chat/stream", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var out = exchange.getResponseBody();
            out.write("data: first\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            out.write("data: second\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.close();
            finished.set(true);
            exchange.close();
        });
        cloud.start();
        var bff = BffApplication.start(0, config(
            "http://127.0.0.1:" + cloud.getAddress().getPort(), 120));
        try {
            var request = HttpRequest.newBuilder(URI.create(
                    "http://127.0.0.1:" + bff.getAddress().getPort() + "/bff/v1/chat/stream"))
                .header("Authorization", "Bearer " + userToken("acct-1", "user-1"))
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
            var response = HttpClient.newHttpClient().send(request,
                HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, response.statusCode());
            assertEquals("text/event-stream", response.headers().firstValue("Content-Type").orElse(""));
            try (var in = response.body()) {
                byte[] buf = new byte[64];
                int n = in.read(buf);
                assertTrue(n > 0, "expected first SSE chunk");
                assertTrue(new String(buf, 0, n, StandardCharsets.UTF_8).contains("first"));
                assertFalse(finished.get(), "BFF 必须先转发首个 chunk，而不是等上游结束");
            }
        } finally {
            bff.stop(0);
            cloud.stop(0);
        }
    }

    @Test
    void streamBillingIsSettledBeforeTheClientSeesEof() throws Exception {
        var cloud = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cloud.createContext("/internal/v1/chat/stream", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var body = """
                event: turn_end
                data: {"type":"turn_end","sessionId":"s-bill","turnId":"t-bill","billing":{"amount":"0.25","currency":"CNY"}}

                """;
            var out = exchange.getResponseBody();
            out.write(body.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.close();
            exchange.close();
        });
        cloud.createContext("/internal/v1/billing/turns/s-bill/t-bill", exchange -> {
            byte[] body = "{\"turnId\":\"t-bill\",\"billing\":{\"amount\":\"0.25\",\"currency\":\"CNY\"}}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        cloud.start();
        var pg = BffTestPg.pg();
        new BffPostgresWalletStore(pg).credit("acct-bill", new java.math.BigDecimal("1.00"), "seed");
        var bff = BffApplication.start(0, config(
            "http://127.0.0.1:" + cloud.getAddress().getPort(), 120));
        try {
            var request = HttpRequest.newBuilder(URI.create(
                    "http://127.0.0.1:" + bff.getAddress().getPort() + "/bff/v1/chat/stream"))
                .header("Authorization", "Bearer " + userToken("acct-bill", "user-bill"))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
            var response = HttpClient.newHttpClient().send(request,
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            assertTrue(response.body().contains("turn_end"), response.body());

            // 客户端已经读到 EOF；此刻账单必须已结算，不能落回异步竞态。
            var bill = new BffPostgresBillStore(pg).find("s-bill", "t-bill").orElseThrow();
            assertEquals(BffBill.Status.SETTLED, bill.status(), bill.toString());
            assertEquals(0, new java.math.BigDecimal("0.75").compareTo(
                new BffPostgresWalletStore(pg).wallet("acct-bill").balance()));
        } finally {
            bff.stop(0);
            cloud.stop(0);
        }
    }

    /** deny-by-default：运维端点/未白名单路径/方法不匹配一律 404，且不得到达 Agent。 */
    @Test
    void deniedOrUnknownProxyPathsAre404AndNeverReachAgent() throws Exception {
        var hits = new AtomicInteger();
        var cloud = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cloud.createContext("/", exchange -> {
            hits.incrementAndGet();
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        cloud.start();
        var bff = BffApplication.start(0, config(
            "http://127.0.0.1:" + cloud.getAddress().getPort(), 120));
        try {
            var token = userToken("acct-deny", "user-deny");
            int port = bff.getAddress().getPort();
            for (String path : new String[]{
                "/bff/v1/scheduler/collect/run",
                "/bff/v1/scheduler/status",
                "/bff/v1/metrics",
                "/bff/v1/metrics/storage",
                "/bff/v1/health/all",
                "/bff/v1/does-not-exist"}) {
                var response = get(port, path, token);
                assertEquals(404, response.statusCode(), path + " → " + response.body());
                assertTrue(response.body().contains("not_found"), response.body());
                assertTrue(response.body().contains("\"code\":\"NOT_FOUND\""), response.body());
            }
            // 方法不匹配（/watch 只允许 GET）同样 404。
            var wrongMethod = HttpRequest.newBuilder(URI.create(
                    "http://127.0.0.1:" + port + "/bff/v1/watch"))
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
            assertEquals(404, HttpClient.newHttpClient().send(wrongMethod,
                HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(0, hits.get(), "被拒路径不得打到 Agent");

            // 白名单内路径仍然透传。
            assertEquals(200, get(port, "/bff/v1/data/stats", token).statusCode());
            assertEquals(1, hits.get());
        } finally {
            bff.stop(0);
            cloud.stop(0);
        }
    }

    @Test
    void rateLimitReturns429() throws Exception {
        var cloud = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cloud.createContext("/internal/v1/data/stats", exchange -> {
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        cloud.start();
        var bff = BffApplication.start(0, config(
            "http://127.0.0.1:" + cloud.getAddress().getPort(), 1));
        try {
            var token = userToken("acct-rate", "user-rate");
            assertEquals(200, get(bff.getAddress().getPort(), "/bff/v1/data/stats", token).statusCode());
            var second = get(bff.getAddress().getPort(), "/bff/v1/data/stats", token);
            assertEquals(429, second.statusCode());
            assertTrue(second.body().contains("rate_limited"));
            assertTrue(second.body().contains("\"code\":\"RATE_LIMITED\""), second.body());
        } finally {
            bff.stop(0);
            cloud.stop(0);
        }
    }

    private static HttpResponse<String> get(int port, String path, String token)
            throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(5)).GET();
        if (token != null) builder.header("Authorization", "Bearer " + token);
        return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
