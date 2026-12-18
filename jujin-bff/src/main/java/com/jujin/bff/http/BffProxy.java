package com.jujin.bff.http;

import com.jujin.bff.billing.BffBillingService;
import com.jujin.bff.billing.BffStreamTap;
import com.jujin.bff.obs.BffLog;
import com.jujin.bff.security.BffJwt;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;

/** Authenticated BFF → Cloud HTTP/SSE proxy. */
final class BffProxy {

    private static final HttpClient UPSTREAM = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();

    private BffProxy() {}

    static void forward(HttpExchange exchange, BffApplication.Config config,
                        String internalToken, String requestId,
                        BffJwt.Claims claims, BffBillingService billing) throws IOException {
        String external = exchange.getRequestURI().getPath();
        String target = config.cloudBase() + BffApplication.INTERNAL_PREFIX
            + external.substring(BffApplication.EXTERNAL_PREFIX.length());
        if (exchange.getRequestURI().getRawQuery() != null) {
            target += "?" + exchange.getRequestURI().getRawQuery();
        }
        byte[] body = BffBodies.readUtf8(exchange).getBytes(StandardCharsets.UTF_8);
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
        HttpResponse<InputStream> response;
        try {
            response = UPSTREAM.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logUpstreamError(exchange, external, requestId, 502, "UPSTREAM_INTERRUPTED", e);
            sendUpstreamError(exchange, 502, "UPSTREAM_INTERRUPTED", "upstream_interrupted");
            return;
        } catch (java.net.http.HttpTimeoutException e) {
            logUpstreamError(exchange, external, requestId, 504, "UPSTREAM_TIMEOUT", e);
            sendUpstreamError(exchange, 504, "UPSTREAM_TIMEOUT", "upstream_timeout");
            return;
        } catch (IOException e) {
            logUpstreamError(exchange, external, requestId, 502, "UPSTREAM_UNAVAILABLE", e);
            sendUpstreamError(exchange, 502, "UPSTREAM_UNAVAILABLE", "upstream_unavailable");
            return;
        }
        String contentType = response.headers().firstValue("Content-Type")
            .orElse("application/json");
        boolean sse = contentType.toLowerCase(Locale.ROOT).contains("text/event-stream");
        if (!sse) {
            byte[] bytes;
            try (InputStream in = response.body()) {
                bytes = in.readAllBytes();
            }
            recordBillIfNeeded(external, response.statusCode(), bytes, claims, billing, requestId);
            BffApplication.send(exchange, response.statusCode(), contentType, bytes);
            return;
        }
        var tap = new BffStreamTap();
        boolean settled = false;
        // body 必须在 try-with-resources 内：sendResponseHeaders 抛错/客户端中途断开也会关闭上游流。
        try (InputStream in = response.body()) {
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
            exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
            exchange.getResponseHeaders().set("X-Request-Id", requestId);
            exchange.sendResponseHeaders(response.statusCode(), 0);
            try (var out = exchange.getResponseBody()) {
                byte[] buffer = new byte[4096];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    tap.acceptBytes(buffer, n);
                    out.write(buffer, 0, n);
                    out.flush();
                }
                // 在关闭下游响应之前完成扣费：客户端收到 EOF 后立即查钱包/账单
                // 必须能看到已结算状态，不能依赖一个异步 finally 的竞态。
                settle(tap.turnEnd(), claims, billing, requestId);
                settled = true;
            }
        } finally {
            if (!settled) settle(tap.turnEnd(), claims, billing, requestId);
        }
    }

    private static void logUpstreamError(HttpExchange exchange, String externalPath,
                                         String requestId, int status, String code,
                                         Exception error) {
        BffLog.warn("upstream_error", "requestId", requestId,
            "method", exchange.getRequestMethod(), "path", externalPath,
            "status", String.valueOf(status), "code", code,
            "error", error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
    }

    private static void sendUpstreamError(HttpExchange exchange, int status, String code,
                                          String message) throws IOException {
        BffApplication.send(exchange, status, "application/json",
            com.jujin.bff.json.BffJson.error(code, message)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static void settle(BffStreamTap.TurnRef ref, BffJwt.Claims claims,
                               BffBillingService billing, String requestId) {
        if (ref == null) return;
        try {
            billing.settleTurn(claims.userId(), claims.accountId(),
                ref.sessionId(), ref.turnId());
        } catch (IOException | RuntimeException e) {
            BffLog.error("sse_billing_failed", e, "requestId", requestId,
                "sessionId", ref.sessionId(), "turnId", ref.turnId());
        }
    }

    private static void recordBillIfNeeded(String externalPath, int status, byte[] body,
                                           BffJwt.Claims claims, BffBillingService billing,
                                           String requestId) {
        String prefix = BffApplication.EXTERNAL_PREFIX + "billing/turns/";
        if (!externalPath.startsWith(prefix) || (status != 200 && status != 404)) return;
        String rest = externalPath.substring(prefix.length());
        String[] parts = rest.split("/");
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) return;
        try {
            if (status == 404) {
                billing.recordPending(claims.userId(), claims.accountId(), parts[0], parts[1]);
            } else {
                billing.recordFromCloud(claims.userId(), claims.accountId(), parts[0], parts[1],
                    new String(body, StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException e) {
            BffLog.error("turn_billing_failed", e, "requestId", requestId,
                "sessionId", parts[0], "turnId", parts[1]);
        }
    }

    private static void copyHeader(HttpExchange exchange, HttpRequest.Builder builder,
                                   String name, String fallback) {
        String value = exchange.getRequestHeaders().getFirst(name);
        builder.header(name, value == null || value.isBlank() ? fallback : value);
    }
}
