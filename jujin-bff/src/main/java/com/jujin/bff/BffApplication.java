package com.jujin.bff;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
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
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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
    static final String LOGIN_PATH = EXTERNAL_PREFIX + "auth/login";
    static final String REFRESH_PATH = EXTERNAL_PREFIX + "auth/refresh";
    static final String LOGOUT_PATH = EXTERNAL_PREFIX + "auth/logout";
    static final String ME_PATH = EXTERNAL_PREFIX + "auth/me";
    static final String RECONCILE_PATH = EXTERNAL_PREFIX + "billing/reconcile";

    private static final HttpClient UPSTREAM = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();

    private BffApplication() {}

    record Config(String cloudBase, String userJwtSecret, String userIssuer, String userAudience,
                  String agentJwtSecret, String agentIssuer, String agentAudience,
                  int rateLimitPerMinute, Duration upstreamTimeout,
                  long accessTokenTtlSeconds, long refreshTokenTtlSeconds,
                  int loginRateLimitPerMinute,
                  String paymentCallbackSecret, String paymentUrl,
                  long reconcileIntervalSeconds, long paymentCallbackToleranceSeconds,
                  long refundWindowHours, BigDecimal refundAutoApproveLimit,
                  String refundApprovalSecret,
                  String dbUrl, String dbUser, String dbPassword,
                  long refreshTokenCleanupIntervalSeconds) {

        /** 兼容旧测试/嵌入调用：数据库必须在启动前通过环境/部署配置提供。 */
        Config(String cloudBase, String userJwtSecret, String userIssuer, String userAudience,
               String agentJwtSecret, String agentIssuer, String agentAudience,
               int rateLimitPerMinute, Duration upstreamTimeout) {
            this(cloudBase, userJwtSecret, userIssuer, userAudience,
                agentJwtSecret, agentIssuer, agentAudience, rateLimitPerMinute, upstreamTimeout,
                900, 30L * 24 * 60 * 60, 10, "", "", 0, 300, 24,
                new BigDecimal("10.00"), "", "", "", "", 3600);
        }
    }

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("BFF_PORT", "8081"));
        String cloudBase = env("BFF_AGENT_URL", env("JUJIN_CLOUD_BASE_URL", "http://127.0.0.1:8080"));
        String userSecret = env("BFF_USER_JWT_SECRET", "");
        String agentSecret = env("BFF_AGENT_JWT_SECRET", "");
        if (userSecret.length() < 32 || agentSecret.length() < 32) {
            throw new IllegalStateException("BFF 未配置 BFF_USER_JWT_SECRET / BFF_AGENT_JWT_SECRET（各至少 32 字符），拒绝启动");
        }
        String dbUrl = env("BFF_DB_URL", "");
        if (dbUrl.isBlank()) {
            throw new IllegalStateException("BFF 未配置 BFF_DB_URL；BFF 现在只支持 PostgreSQL 存储");
        }
        var config = new Config(cloudBase, userSecret,
            env("BFF_USER_JWT_ISSUER", "jujin-users"),
            env("BFF_USER_JWT_AUDIENCE", "jujin-bff"),
            agentSecret,
            env("BFF_AGENT_JWT_ISSUER", "jujin-bff"),
            env("BFF_AGENT_JWT_AUDIENCE", "jujin-agent"),
            Integer.parseInt(env("BFF_RATE_LIMIT_PER_MINUTE", "120")),
            Duration.ofSeconds(Long.parseLong(env("BFF_UPSTREAM_TIMEOUT_SECONDS", "600"))),
            Long.parseLong(env("BFF_ACCESS_TOKEN_TTL_SECONDS", "900")),
            Long.parseLong(env("BFF_REFRESH_TOKEN_TTL_SECONDS", "2592000")),
            Integer.parseInt(env("BFF_LOGIN_RATE_LIMIT_PER_MINUTE", "10")),
            env("BFF_PAYMENT_CALLBACK_SECRET", ""),
            env("BFF_PAYMENT_URL", ""),
            Long.parseLong(env("BFF_RECONCILE_INTERVAL_SECONDS", "60")),
            Long.parseLong(env("BFF_PAYMENT_CALLBACK_TOLERANCE_SECONDS", "300")),
            Long.parseLong(env("BFF_REFUND_WINDOW_HOURS", "24")),
            new BigDecimal(env("BFF_REFUND_AUTO_APPROVE_LIMIT", "10.00")),
            env("BFF_REFUND_APPROVAL_SECRET", ""),
            dbUrl,
            env("BFF_DB_USERNAME", ""),
            env("BFF_DB_PASSWORD", ""),
            Long.parseLong(env("BFF_REFRESH_TOKEN_CLEANUP_INTERVAL_SECONDS", "3600")));
        var runtime = start(port, config);
        Runtime.getRuntime().addShutdownHook(new Thread(runtime::close, "bff-shutdown"));
        System.out.println("jujin-bff listening on 0.0.0.0:" + port);
    }

    static BffRuntime start(int port, Config config) throws IOException {
        var server = HttpServer.create(new InetSocketAddress(port), 0);
        var limiter = new RateLimiter(config.rateLimitPerMinute());
        var stats = new BffMaintenanceStats();
        var stores = BffStorageFactory.create(config);
        var refreshTokens = stores.refresh();
        var loginLimiter = stores.loginRate();
        var readiness = stores.readiness();
        var wallets = stores.wallets();
        var bills = stores.bills();
        var topups = stores.topups();
        var topupService = new BffTopupService(topups, wallets);
        var billingClient = new BffBillingClient(config.cloudBase(), config.agentJwtSecret(),
            config.agentIssuer(), config.agentAudience());
        var billing = new BffBillingService(bills, wallets, billingClient::fetch,
            new BffRefundPolicy(config.refundWindowHours(), config.refundAutoApproveLimit(),
                config.refundApprovalSecret()));
        var auth = new BffAuthService(
            stores.users(),
            refreshTokens,
            config.userJwtSecret(), config.userIssuer(), config.userAudience(),
            config.accessTokenTtlSeconds());
        server.createContext("/", exchange -> route(exchange, config, limiter, loginLimiter,
            stats, readiness, auth, wallets, bills, billing, topups, topupService));
        server.start();
        java.util.concurrent.ScheduledExecutorService scheduler = null;
        if (config.reconcileIntervalSeconds() > 0
                || config.refreshTokenCleanupIntervalSeconds() > 0) {
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                var t = new Thread(r, "bff-maintenance");
                t.setDaemon(true);
                return t;
            });
            if (config.reconcileIntervalSeconds() > 0) {
                long seconds = Math.max(10, config.reconcileIntervalSeconds());
                scheduler.scheduleWithFixedDelay(() -> {
                    long started = System.nanoTime();
                    try {
                        var result = billing.reconcileAll();
                        long durationMs = (System.nanoTime() - started) / 1_000_000;
                        stats.reconcile(result.checked(), result.settled(), result.failed(),
                            result.pending(), durationMs);
                        System.err.printf("[bff] maintenance event=reconcile durationMs=%d "
                                + "checked=%d settled=%d failed=%d pending=%d%n",
                            durationMs, result.checked(), result.settled(),
                            result.failed(), result.pending());
                    } catch (RuntimeException e) {
                        long durationMs = (System.nanoTime() - started) / 1_000_000;
                        stats.reconcileFailed(durationMs);
                        System.err.printf("[bff] maintenance event=reconcile_failed "
                            + "durationMs=%d error=%s%n", durationMs, e.getMessage());
                    }
                }, seconds, seconds, TimeUnit.SECONDS);
            }
            if (config.refreshTokenCleanupIntervalSeconds() > 0) {
                long seconds = Math.max(10, config.refreshTokenCleanupIntervalSeconds());
                scheduler.scheduleWithFixedDelay(() -> {
                    long started = System.nanoTime();
                    try {
                        int refreshPurged = refreshTokens.purgeExpired();
                        int loginPurged = loginLimiter.purgeBefore(
                            Instant.now().getEpochSecond() / 60 - 2);
                        long durationMs = (System.nanoTime() - started) / 1_000_000;
                        stats.cleanup(refreshPurged, loginPurged, durationMs);
                        var snapshot = stats.snapshot();
                        System.err.printf("[bff] maintenance event=cleanup durationMs=%d "
                                + "refreshPurged=%d loginWindowsPurged=%d "
                                + "loginRateLimited=%d loginRateUnavailable=%d "
                                + "cleanupFailures=%d%n",
                            durationMs, refreshPurged, loginPurged,
                            snapshot.loginRateLimited(), snapshot.loginRateUnavailable(),
                            snapshot.cleanupFailures());
                    } catch (Exception e) {
                        long durationMs = (System.nanoTime() - started) / 1_000_000;
                        stats.cleanupFailed(durationMs);
                        System.err.printf("[bff] maintenance event=cleanup_failed durationMs=%d "
                            + "cleanupFailures=%d error=%s%n", durationMs,
                            stats.snapshot().cleanupFailures(), e.getMessage());
                    }
                }, seconds, seconds, TimeUnit.SECONDS);
            }
        }
        return new BffRuntime(server, scheduler, stores.closeable());
    }

    static void route(HttpExchange exchange, Config config, RateLimiter limiter,
                      BffLoginRateLimiterPort loginLimiter, BffMaintenanceStats stats,
                      BffReadinessPort readiness, BffAuthService auth,
                      BffWalletStorePort wallets, BffBillStorePort bills,
                      BffBillingService billing, BffTopupStorePort topups,
                      BffTopupService topupService) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            if ("/healthz".equals(path)) {
                send(exchange, 200, "application/json", HEALTH_JSON.getBytes(StandardCharsets.UTF_8));
                return;
            }
            if ("/readyz".equals(path)) {
                boolean ready = readiness.ready();
                send(exchange, ready ? 200 : 503, "application/json",
                    (ready ? "{\"status\":\"ready\",\"service\":\"jujin-bff\"}"
                        : "{\"status\":\"not_ready\",\"service\":\"jujin-bff\"}")
                        .getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (!path.startsWith(EXTERNAL_PREFIX)) {
                send(exchange, 404, "application/json",
                    "{\"error\":\"not_found\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (path.equals(LOGIN_PATH) || path.equals(REFRESH_PATH) || path.equals(LOGOUT_PATH)) {
                handleAuth(exchange, auth, loginLimiter, stats, path);
                return;
            }
            if (path.equals(EXTERNAL_PREFIX + "payments/callback")) {
                handlePaymentCallback(exchange, config, topupService);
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
            if (path.equals(ME_PATH)) {
                try {
                    sendJson(exchange, 200, auth.me(claims).toJson());
                } catch (BffAuthService.AuthException e) {
                    sendJson(exchange, e.status, BffJson.error(e.code, e.getMessage()));
                }
                return;
            }
            if (path.equals(EXTERNAL_PREFIX + "wallet/topups")) {
                if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    int limit = intQuery(exchange, "limit", 20);
                    var rows = topupService.list(claims.accountId(), limit).stream()
                        .map(BffTopup::toMap).toList();
                    sendJson(exchange, 200, BffJson.object(Map.of("topups", rows)));
                    return;
                }
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendJson(exchange, 405, BffJson.error("METHOD_NOT_ALLOWED", "只支持 GET/POST"));
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8);
                var fields = BffJson.scalarFields(body);
                try {
                    var topup = topupService.create(claims.accountId(),
                        new java.math.BigDecimal(fields.getOrDefault("amount", "")),
                        fields.get("idempotencyKey"));
                    var out = new java.util.LinkedHashMap<String, Object>(topup.toMap());
                    if (!config.paymentUrl().isBlank()) out.put("paymentUrl", config.paymentUrl());
                    sendJson(exchange, 201, BffJson.object(out));
                } catch (NumberFormatException e) {
                    sendJson(exchange, 400, BffJson.error("INVALID_AMOUNT", "amount 不是合法金额"));
                } catch (IllegalArgumentException e) {
                    sendJson(exchange, 400, BffJson.error("INVALID_REQUEST", e.getMessage()));
                }
                return;
            }
            if (path.startsWith(EXTERNAL_PREFIX + "bills/") && path.endsWith("/refund")) {
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendJson(exchange, 405, BffJson.error("METHOD_NOT_ALLOWED", "退款只接受 POST"));
                    return;
                }
                String billId = path.substring((EXTERNAL_PREFIX + "bills/").length(),
                    path.length() - "/refund".length());
                String approval = exchange.getRequestHeaders().getFirst("X-BFF-Refund-Approval");
                try {
                    var bill = billing.refund(claims.accountId(), billId, approval);
                    sendJson(exchange, 200, BffJson.object(bill.toMap()));
                } catch (BffBillingService.RefundException e) {
                    sendJson(exchange, e.status, BffJson.error(e.code, e.getMessage()));
                } catch (IllegalArgumentException e) {
                    sendJson(exchange, 404, BffJson.error("BILL_NOT_FOUND", e.getMessage()));
                }
                return;
            }
            if (path.equals(EXTERNAL_PREFIX + "wallet")) {
                sendJson(exchange, 200, BffJson.object(wallets.wallet(claims.accountId()).toMap()));
                return;
            }
            if (path.equals(EXTERNAL_PREFIX + "wallet/transactions")) {
                int limit = intQuery(exchange, "limit", 20);
                var rows = wallets.transactions(claims.accountId(), limit).stream()
                    .map(BffWalletTransaction::toMap).toList();
                sendJson(exchange, 200, BffJson.object(Map.of("transactions", rows)));
                return;
            }
            if (path.equals(EXTERNAL_PREFIX + "bills")) {
                int limit = intQuery(exchange, "limit", 20);
                var rows = bills.list(claims.accountId(), limit).stream()
                    .map(BffBill::toMap).toList();
                sendJson(exchange, 200, BffJson.object(Map.of("bills", rows)));
                return;
            }
            if (path.equals(RECONCILE_PATH)) {
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendJson(exchange, 405, BffJson.error("METHOD_NOT_ALLOWED",
                        "对账端点只接受 POST"));
                    return;
                }
                sendJson(exchange, 200, BffJson.object(
                    billing.reconcile(claims.accountId()).toMap()));
                return;
            }
            String requestId = exchange.getRequestHeaders().getFirst("X-Request-Id");
            if (requestId == null || requestId.isBlank()) requestId = UUID.randomUUID().toString();
            String internal = BffJwt.mint(config.agentJwtSecret(), config.agentIssuer(),
                config.agentAudience(), claims.userId(), claims.accountId(), requestId,
                Instant.now(), 60);
            proxy(exchange, config, internal, requestId, claims, billing);
        }
    }

    private static void handlePaymentCallback(HttpExchange exchange, Config config,
                                              BffTopupService topups) throws IOException {
        if (config.paymentCallbackSecret().length() < 32) {
            sendJson(exchange, 503, BffJson.error("PAYMENT_CALLBACK_NOT_CONFIGURED",
                "支付回调未配置 BFF_PAYMENT_CALLBACK_SECRET"));
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, BffJson.error("METHOD_NOT_ALLOWED", "回调只接受 POST"));
            return;
        }
        byte[] raw = exchange.getRequestBody().readAllBytes();
        String body = new String(raw, StandardCharsets.UTF_8);
        String signature = exchange.getRequestHeaders().getFirst("X-BFF-Payment-Signature");
        String timestamp = exchange.getRequestHeaders().getFirst("X-BFF-Payment-Timestamp");
        if (!BffSignature.verify(config.paymentCallbackSecret(), timestamp, body, signature,
                Instant.now().getEpochSecond(), config.paymentCallbackToleranceSeconds())) {
            sendJson(exchange, 401, BffJson.error("INVALID_SIGNATURE",
                "回调签名无效或时间戳超出重放窗口"));
            return;
        }
        var fields = BffJson.scalarFields(body);
        String id = fields.get("topupId");
        if (id == null || id.isBlank()) {
            sendJson(exchange, 400, BffJson.error("INVALID_REQUEST", "缺少 topupId"));
            return;
        }
        try {
            BffTopup topup;
            if ("PAID".equalsIgnoreCase(fields.getOrDefault("status", ""))) {
                topup = topups.markPaid(id, fields.get("providerRef"));
            } else if ("FAILED".equalsIgnoreCase(fields.getOrDefault("status", ""))) {
                topup = topups.markFailed(id);
            } else {
                sendJson(exchange, 400, BffJson.error("INVALID_REQUEST", "status 只支持 PAID/FAILED"));
                return;
            }
            sendJson(exchange, 200, BffJson.object(topup.toMap()));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 404, BffJson.error("TOPUP_NOT_FOUND", e.getMessage()));
        }
    }

    private static void handleAuth(HttpExchange exchange, BffAuthService auth,
                                   BffLoginRateLimiterPort loginLimiter, BffMaintenanceStats stats,
                                   String path) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405,
                BffJson.error("METHOD_NOT_ALLOWED", "认证端点只接受 POST"));
            return;
        }
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        var fields = BffJson.stringFields(body);
        try {
            if (path.equals(LOGIN_PATH)) {
                String username = required(fields, "username");
                String password = required(fields, "password");
                boolean allowed;
                try {
                    allowed = loginLimiter.allow("login:" + username.toLowerCase(Locale.ROOT));
                } catch (RuntimeException e) {
                    stats.loginRateUnavailable();
                    sendJson(exchange, 503, BffJson.error("RATE_LIMIT_UNAVAILABLE",
                        "登录限流暂不可用，请稍后重试"));
                    return;
                }
                if (!allowed) {
                    stats.loginRateLimited();
                    sendJson(exchange, 429, BffJson.error("RATE_LIMITED",
                        "登录尝试过于频繁，请稍后重试"));
                    return;
                }
                sendJson(exchange, 200, auth.login(username, password).toJson());
                return;
            }
            if (path.equals(REFRESH_PATH)) {
                String refresh = required(fields, "refreshToken");
                sendJson(exchange, 200, auth.refresh(refresh).toJson());
                return;
            }
            String refresh = required(fields, "refreshToken");
            boolean revoked = auth.logout(refresh);
            sendJson(exchange, 200, BffJson.object(Map.of("revoked", revoked)));
        } catch (BffJson.MissingField e) {
            sendJson(exchange, 400, BffJson.error("INVALID_REQUEST", e.getMessage()));
        } catch (BffAuthService.AuthException e) {
            sendJson(exchange, e.status, BffJson.error(e.code, e.getMessage()));
        }
    }

    private static String required(Map<String, String> fields, String key)
            throws BffJson.MissingField {
        String v = fields.get(key);
        if (v == null || v.isBlank()) throw new BffJson.MissingField("缺少 " + key);
        return v;
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        send(exchange, status, "application/json", json.getBytes(StandardCharsets.UTF_8));
    }

    private static void proxy(HttpExchange exchange, Config config,
                              String internalToken, String requestId,
                              BffJwt.Claims claims, BffBillingService billing) throws IOException {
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
                recordBillIfNeeded(external, response.statusCode(), bytes, claims, billing);
                send(exchange, response.statusCode(), contentType, bytes);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
            exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
            exchange.getResponseHeaders().set("X-Request-Id", requestId);
            exchange.sendResponseHeaders(response.statusCode(), 0);
            var tap = new BffStreamTap();
            try (InputStream in = response.body();
                 var out = exchange.getResponseBody()) {
                byte[] buffer = new byte[4096];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    tap.accept(new String(buffer, 0, n, StandardCharsets.UTF_8));
                    out.write(buffer, 0, n);
                    out.flush();
                }
            } finally {
                var ref = tap.turnEnd();
                if (ref != null) {
                    try {
                        billing.settleTurn(claims.userId(), claims.accountId(),
                            ref.sessionId(), ref.turnId());
                    } catch (IOException e) {
                        System.err.println("[bff] SSE turn_end 账单处理失败: " + e.getMessage());
                    }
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

    private static void recordBillIfNeeded(String externalPath, int status, byte[] body,
                                           BffJwt.Claims claims, BffBillingService billing) {
        String prefix = EXTERNAL_PREFIX + "billing/turns/";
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
        } catch (IOException e) {
            // 账单落账失败不能把已经拿到的 Cloud 账单改成代理失败。
            System.err.println("[bff] turn_bill 记账失败: " + e.getMessage());
        }
    }

    private static void copyHeader(HttpExchange exchange, HttpRequest.Builder builder,
                                   String name, String fallback) {
        String value = exchange.getRequestHeaders().getFirst(name);
        builder.header(name, value == null || value.isBlank() ? fallback : value);
    }

    private static int intQuery(HttpExchange exchange, String key, int fallback) {
        String raw = exchange.getRequestURI().getQuery();
        if (raw == null) return fallback;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            if (!key.equals(pair.substring(0, eq))) continue;
            try {
                return Integer.parseInt(pair.substring(eq + 1));
            } catch (NumberFormatException e) {
                return fallback;
            }
        }
        return fallback;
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
