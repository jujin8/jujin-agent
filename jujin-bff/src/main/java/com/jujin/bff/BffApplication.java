package com.jujin.bff;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 独立 BFF 入口。这里只做 HTTP 合约、认证边界和到 cloud internal API 的代理；
 * 不 import engine/cloud 的任何 Java 类型，也不读取它们的数据库。
 */
public final class BffApplication {

    public static final String HEALTH_JSON = "{\"status\":\"ok\",\"service\":\"jujin-bff\"}";
    public static final String INTERNAL_PREFIX = "/internal/v1/";
    public static final String EXTERNAL_PREFIX = "/bff/v1/";

    private BffApplication() {}

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("BFF_PORT", "8081"));
        String cloudBase = System.getenv().getOrDefault("JUJIN_CLOUD_BASE_URL", "http://127.0.0.1:8080");
        String token = System.getenv().getOrDefault("JUJIN_CLOUD_INTERNAL_TOKEN", "");
        start(port, cloudBase, token);
        System.out.println("jujin-bff listening on 0.0.0.0:" + port);
    }

    static HttpServer start(int port, String cloudBase, String internalToken) throws IOException {
        var server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", exchange -> route(exchange, cloudBase, internalToken));
        server.start();
        return server;
    }

    static void route(HttpExchange exchange, String cloudBase, String internalToken) throws IOException {
        try (exchange) {
            if ("/healthz".equals(exchange.getRequestURI().getPath())) {
                send(exchange, 200, "application/json", HEALTH_JSON.getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (!exchange.getRequestURI().getPath().startsWith(EXTERNAL_PREFIX)) {
                send(exchange, 404, "application/json", "{\"error\":\"not_found\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String subject = exchange.getRequestHeaders().getFirst("X-BFF-Subject");
            if (subject == null || subject.isBlank()) {
                send(exchange, 401, "application/json", "{\"error\":\"unauthenticated\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            proxy(exchange, cloudBase, internalToken);
        }
    }

    private static void proxy(HttpExchange exchange, String cloudBase, String token) throws IOException {
        String external = exchange.getRequestURI().getPath();
        String target = cloudBase + INTERNAL_PREFIX + external.substring(EXTERNAL_PREFIX.length());
        if (exchange.getRequestURI().getRawQuery() != null) {
            target += "?" + exchange.getRequestURI().getRawQuery();
        }
        byte[] body = exchange.getRequestBody().readAllBytes();
        var builder = HttpRequest.newBuilder(URI.create(target))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", exchange.getRequestHeaders().getFirst("Content-Type") == null
                ? "application/json" : exchange.getRequestHeaders().getFirst("Content-Type"));
        if (!token.isBlank()) builder.header("Authorization", "Bearer " + token);
        String subject = exchange.getRequestHeaders().getFirst("X-BFF-Subject");
        if (subject != null && !subject.isBlank()) builder.header("X-BFF-Subject", subject);
        builder.method(exchange.getRequestMethod(),
            body.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        try {
            var response = HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            String contentType = response.headers().firstValue("Content-Type").orElse("application/json");
            send(exchange, response.statusCode(), contentType, response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            send(exchange, 502, "application/json", "{\"error\":\"upstream_interrupted\"}".getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            send(exchange, 502, "application/json", "{\"error\":\"upstream_unavailable\"}".getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void send(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }
}
