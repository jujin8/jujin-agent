package com.jujin.bff;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 独立 BFF 入口：验证外部用户 JWT，为每次 Cloud 调用签发短时内部 JWT，并原样流式
 * 转发 SSE。BFF 不 import engine/cloud Java 类型，也不读取它们的数据库。
 *
 * <p>身份只来自外部签名 token；{@code X-BFF-Subject} 不再被信任。
 */
public final class BffApplication {

    public static final String HEALTH_JSON = "{\"status\":\"ok\",\"service\":\"jujin-bff\"}";
    public static final String INTERNAL_PREFIX = "/internal/v1/";
    public static final String EXTERNAL_PREFIX = "/bff/v1/";

    private static final HttpClient UPSTREAM = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();

    private BffApplication() {}

    record Config(String cloudBase, String userJwtSecret, String userIssuer, String userAudience,
                  String agentJwtSecret, String agentIssuer, String agentAudience,
                  int rateLimitPerMinute, Duration upstreamTimeout) {}

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("BFF_PORT", "8081"));
        String cloudBase = env("BFF_AGENT_URL", env("JUJIN_CLOUD_BASE_URL", "http://127.0.0.1:8080"));
        String userSecret = env("BFF_USER_JWT_SECRET", "");
        String agentSecret = env("BFF_AGENT_JWT_SECRET", "");
        if (userSecret.length() < 32 || agentSecret.length() < 32) {
            throw new IllegalStateException("BFF 未配置 BFF_USER_JWT_SECRET / BFF_AGENT_JWT_SECRET（各至少 32 字符），拒绝启动");
        }
        var config = new Config(cloudBase, userSecret,
            env("BFF_USER_JWT_ISSUER", "jujin-users"),
            env("BFF_USER_JWT_AUDIENCE", "jujin-bff"),
            agentSecret,
            env("BFF_AGENT_JWT_ISSUER", "jujin-bff"),
            env("BFF_AGENT_JWT_AUDIENCE", "jujin-agent"),
            Integer.parseInt(env("BFF_RATE_LIMIT_PER_MINUTE", "120")),
            Duration.ofSeconds(Long.parseLong(env("BFF_UPSTREAM_TIMEOUT_SECONDS", "600"))));
        start(port, config);
        System.out.println("jujin-bff listening on 0.0.0.0:" + port);
    }

    static HttpServer start(int port, Config config) throws IOException {
        var server = HttpServer.create(new InetSocketAddress(port), 0);
        var limiter = new RateLimiter(config.rateLimitPerMinute());
        server.createContext("/", exchange -> route(exchange, config, limiter));
        server.start();
        return server;
    }

    static void route(HttpExchange exchange, Config config, RateLimiter limiter) throws IOException {
        try (exchange) {
            if ("/healthz".equals(exchange.getRequestURI().getPath())) {
                send(exchange, 200, "application/json", HEALTH_JSON.getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (!exchange.getRequestURI().getPath().startsWith(EXTERNAL_PREFIX)) {
                send(exchange, 404, "application/json",
                    "{\"error\":\"not_found\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            String external = bearer(authorization);
            BffJwt.Claims claims;
            try {
                claims = BffJwt.verify(external, config.userJwtSecret(),
                    config.userIssuer(), config.userAudience());
            } catch (BffJwt.InvalidToken e) {
                send(exchange, 401, "application/json",
                    json("error", "unauthenticated", "detail", e.getMessage()));
                return;
            }
            if (!limiter.allow(claims.accountId())) {
                send(exchange, 429, "application/json",
                    json("error", "rate_limited", "detail", "请求过于频繁，请稍后重试"));
                return;
            }
            String requestId = exchange.getRequestHeaders().getFirst("X-Request-Id");
            if (requestId == null || requestId.isBlank()) requestId = UUID.randomUUID().toString();
            String internal = BffJwt.mint(config.agentJwtSecret(), config.agentIssuer(),
                config.agentAudience(), claims.userId(), claims.accountId(), requestId,
                Instant.now(), 60);
            proxy(exchange, config, internal, requestId);
        }
    }

    private static void proxy(HttpExchange exchange, Config config,
                              String internalToken, String requestId) throws IOException {
        String external = exchange.getRequestURI().getPath();
        String target = config.cloudBase() + INTERNAL_PREFIX + external.substring(EXTERNAL_PREFIX.length());
        if (exchange.getRequestURI().getRawQuery() != null) {
            target += "?" + exchange.getRequestURI().getRawQuery();
        }
        byte[] body = exchange.getRequestBody().readAllBytes();
        var builder = HttpRequest.newBuilder(URI.create(target))
            .timeout(config.upstreamTimeout())
            .header("Authorization", "Bearer " + internalToken)
            .header("X-Request-Id", requestId);
        copyHeader(exchange, builder, "Content-Type", "application/json");
        copyHeader(exchange, builder, "Accept", "application/json");
        copyHeader(exchange, builder, "X-Agent-Protocol", "1");
        builder.method(exchange.getRequestMethod(),
            body.length == 0 ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body));
        try {
            var response = UPSTREAM.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            String contentType = response.headers().firstValue("Content-Type")
                .orElse("application/json");
            boolean sse = contentType.toLowerCase(Locale.ROOT).contains("text/event-stream");
            if (!sse) {
                byte[] bytes;
                try (InputStream in = response.body()) {
                    bytes = in.readAllBytes();
                }
                send(exchange, response.statusCode(), contentType, bytes);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
            exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
            exchange.getResponseHeaders().set("X-Request-Id", requestId);
            exchange.sendResponseHeaders(response.statusCode(), 0);
            try (InputStream in = response.body();
                 var out = exchange.getResponseBody()) {
                byte[] buffer = new byte[4096];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    out.write(buffer, 0, n);
                    out.flush();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            send(exchange, 502, "application/json",
                "{\"error\":\"upstream_interrupted\"}".getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            // 客户端断开或上游中断；连接已经关闭时不再尝试写响应。
            throw e;
        }
    }

    private static void copyHeader(HttpExchange exchange, HttpRequest.Builder builder,
                                   String name, String fallback) {
        String value = exchange.getRequestHeaders().getFirst(name);
        builder.header(name, value == null || value.isBlank() ? fallback : value);
    }

    private static String bearer(String authorization) {
        if (authorization == null) return "";
        String s = authorization.strip();
        if (!s.regionMatches(true, 0, "Bearer ", 0, 7)) return "";
        return s.substring(7).strip();
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? fallback : v.strip();
    }

    private static byte[] json(String k1, String v1, String k2, String v2) {
        return ("{\"" + k1 + "\":\"" + escape(v1) + "\",\"" + k2 + "\":\"" + escape(v2) + "\"}")
            .getBytes(StandardCharsets.UTF_8);
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void send(HttpExchange exchange, int status, String contentType, byte[] body)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    /** 每账户每分钟固定窗口；limit<=0 关闭。 */
    static final class RateLimiter {
        private final int limit;
        private final Map<String, ArrayDeque<Long>> windows = new ConcurrentHashMap<>();

        RateLimiter(int limit) { this.limit = limit; }

        boolean allow(String accountId) {
            if (limit <= 0) return true;
            long now = System.currentTimeMillis();
            long minute = now / 60_000;
            var window = windows.computeIfAbsent(accountId, k -> new ArrayDeque<>());
            synchronized (window) {
                while (!window.isEmpty() && window.peekFirst() < minute) window.pollFirst();
                if (window.size() >= limit) return false;
                window.addLast(minute);
                return true;
            }
        }
    }
}
