package com.jujin.bff.http;

import com.jujin.bff.auth.BffAuthService;
import com.jujin.bff.billing.BffBillingService;
import com.jujin.bff.billing.BffBillAlertService;
import com.jujin.bff.billing.BffPaymentException;
import com.jujin.bff.billing.payment.BffPaymentProvider;
import com.jujin.bff.billing.payment.BffPaymentProviderRegistry;
import com.jujin.bff.json.BffJson;
import com.jujin.bff.obs.BffLog;
import com.jujin.bff.model.BffBill;
import com.jujin.bff.model.BffTopup;
import com.jujin.bff.model.BffWalletTransaction;
import com.jujin.bff.port.BffBillStorePort;
import com.jujin.bff.port.BffLoginRateLimiterPort;
import com.jujin.bff.port.BffReadinessPort;
import com.jujin.bff.port.BffTopupStorePort;
import com.jujin.bff.port.BffPaymentEventPort;
import com.jujin.bff.port.BffWalletStorePort;
import com.jujin.bff.security.BffJwt;
import com.jujin.bff.security.BffSignature;
import com.jujin.bff.wallet.BffTopupService;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** BFF HTTP routing and request/response adaptation. */
final class BffHttpRouter {

    private final BffApplication.Config config;
    private final BffApplication.RateLimiter limiter;
    private final BffLoginRateLimiterPort loginLimiter;
    private final BffMaintenanceStats stats;
    private final BffReadinessPort readiness;
    private final BffAuthService auth;
    private final BffWalletStorePort wallets;
    private final BffBillStorePort bills;
    private final BffBillingService billing;
    private final BffTopupStorePort topups;
    private final BffTopupService topupService;
    private final BffBillAlertService alerts;
    private final BffPaymentProviderRegistry paymentProviders;
    private final BffPaymentEventPort paymentEvents;

    BffHttpRouter(BffApplication.Config config, BffApplication.RateLimiter limiter,
                  BffLoginRateLimiterPort loginLimiter, BffMaintenanceStats stats,
                  BffReadinessPort readiness, BffAuthService auth,
                  BffWalletStorePort wallets, BffBillStorePort bills,
                  BffBillingService billing, BffTopupStorePort topups,
                  BffTopupService topupService, BffBillAlertService alerts,
                  BffPaymentProviderRegistry paymentProviders,
                  BffPaymentEventPort paymentEvents) {
        this.config = config;
        this.limiter = limiter;
        this.loginLimiter = loginLimiter;
        this.stats = stats;
        this.readiness = readiness;
        this.auth = auth;
        this.wallets = wallets;
        this.bills = bills;
        this.billing = billing;
        this.topups = topups;
        this.topupService = topupService;
        this.alerts = alerts;
        this.paymentProviders = paymentProviders;
        this.paymentEvents = paymentEvents;
    }

    private static final java.util.regex.Pattern REQUEST_ID =
        java.util.regex.Pattern.compile("[A-Za-z0-9._-]{1,64}");

    void handle(HttpExchange exchange) throws IOException {
        long startedNanos = System.nanoTime();
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        String requestId = requestId(exchange);
        exchange.getResponseHeaders().set("X-Request-Id", requestId);
        try (exchange) {
            try {
                route(exchange, requestId);
            } catch (BffBodies.TooLarge e) {
                BffLog.warn("request_too_large", "requestId", requestId,
                    "method", method, "path", path);
                sendJson(exchange, 413, BffJson.error("PAYLOAD_TOO_LARGE", e.getMessage()));
            } catch (RuntimeException | IOException e) {
                // route() 内底层异常（Postgres 故障、上游连接失败、认证/账单 IOException）若逃出
                // HttpHandler，com.sun.net.httpserver 会直接断连不给任何 JSON/状态码。
                BffLog.error("request_unhandled_error", e, "requestId", requestId,
                    "method", method, "path", path);
                if (exchange.getResponseCode() == -1) {
                    try {
                        sendJson(exchange, 500, BffJson.error("INTERNAL_ERROR", "internal_error"));
                    } catch (IOException ignored) {
                        // 客户端已断开，无法再写响应
                    }
                }
            } finally {
                int status = exchange.getResponseCode();
                long durationMs = (System.nanoTime() - startedNanos) / 1_000_000;
                if (!quietProbe(path, status)) {
                    BffLog.info("http_request", "requestId", requestId,
                        "method", method, "path", path,
                        "status", String.valueOf(status),
                        "durationMs", String.valueOf(durationMs));
                }
            }
        }
    }

    /** 成功的基础探针不逐条刷 access log；失败（如 readyz 503）仍记录。 */
    private static boolean quietProbe(String path, int status) {
        if (status >= 400) return false;
        return "/healthz".equals(path) || "/readyz".equals(path) || "/meta".equals(path);
    }

    /** 只接受安全短字符的 X-Request-Id；否则生成新的，避免日志/上游头注入。 */
    private static String requestId(HttpExchange exchange) {
        String raw = exchange.getRequestHeaders().getFirst("X-Request-Id");
        if (raw != null) {
            String stripped = raw.strip();
            if (REQUEST_ID.matcher(stripped).matches()) return stripped;
        }
        return UUID.randomUUID().toString();
    }

    private void route(HttpExchange exchange, String requestId) throws IOException {
            String path = exchange.getRequestURI().getPath();
            if ("/healthz".equals(path)) {
                sendJson(exchange, 200, BffApplication.HEALTH_JSON);
                return;
            }
            if ("/meta".equals(path)) {
                sendJson(exchange, 200, BffJson.object(hostProfile()));
                return;
            }
            if ("/readyz".equals(path)) {
                boolean ready = readiness.ready();
                sendJson(exchange, ready ? 200 : 503,
                    ready ? "{\"status\":\"ready\",\"service\":\"jujin-bff\"}"
                        : "{\"status\":\"not_ready\",\"service\":\"jujin-bff\"}");
                return;
            }
            if (!path.startsWith(BffApplication.EXTERNAL_PREFIX)) {
                sendJson(exchange, 404, BffJson.error("NOT_FOUND", "not_found"));
                return;
            }
            if (path.equals(BffApplication.LOGIN_PATH)
                    || path.equals(BffApplication.REFRESH_PATH)
                    || path.equals(BffApplication.LOGOUT_PATH)) {
                handleAuth(exchange, path);
                return;
            }
            if (path.equals(BffApplication.EXTERNAL_PREFIX + "payments/callback")) {
                handlePaymentCallback(exchange);
                return;
            }
            if (path.startsWith(BffApplication.EXTERNAL_PREFIX + "payments/callback/")) {
                handleProviderCallback(exchange,
                    path.substring((BffApplication.EXTERNAL_PREFIX + "payments/callback/").length()));
                return;
            }
            if (path.startsWith(BffApplication.EXTERNAL_PREFIX + "payments/refund/callback/")) {
                handleRefundCallback(exchange,
                    path.substring((BffApplication.EXTERNAL_PREFIX + "payments/refund/callback/").length()));
                return;
            }
            if (path.equals(BffApplication.REFUND_RECONCILE_PATH)) {
                handleRefundReconcile(exchange);
                return;
            }
            BffJwt.Claims claims;
            try {
                claims = BffJwt.verify(bearer(exchange.getRequestHeaders().getFirst("Authorization")),
                    config.userJwtSecret(), config.userIssuer(), config.userAudience());
            } catch (BffJwt.InvalidToken e) {
                sendJson(exchange, 401, BffJson.error("UNAUTHENTICATED", "unauthenticated",
                    Map.of("detail", e.getMessage() == null ? "" : e.getMessage())));
                return;
            }
            if (!limiter.allow(claims.accountId())) {
                sendJson(exchange, 429, BffJson.error("RATE_LIMITED", "rate_limited",
                    Map.of("detail", "请求过于频繁，请稍后重试")));
                return;
            }
            if (path.equals(BffApplication.ME_PATH)) {
                try {
                    sendJson(exchange, 200, auth.me(claims).toJson());
                } catch (BffAuthService.AuthException e) {
                    sendJson(exchange, e.status, BffJson.error(e.code, e.getMessage()));
                }
                return;
            }
            if (path.equals(BffApplication.EXTERNAL_PREFIX + "wallet/topups")) {
                handleTopups(exchange, claims);
                return;
            }
            if (path.startsWith(BffApplication.EXTERNAL_PREFIX + "wallet/topups/")
                    && path.endsWith("/refund")) {
                handleTopupRefund(exchange, claims, path);
                return;
            }
            if (path.startsWith(BffApplication.EXTERNAL_PREFIX + "bills/")
                    && path.endsWith("/refund")) {
                handleRefund(exchange, claims, path);
                return;
            }
            if (path.equals(BffApplication.EXTERNAL_PREFIX + "wallet")) {
                sendJson(exchange, 200, BffJson.object(wallets.wallet(claims.accountId()).toMap()));
                return;
            }
            if (path.equals(BffApplication.EXTERNAL_PREFIX + "wallet/transactions")) {
                var rows = wallets.transactions(claims.accountId(), intQuery(exchange, "limit", 20))
                    .stream().map(BffWalletTransaction::toMap).toList();
                sendJson(exchange, 200, BffJson.object(Map.of("transactions", rows)));
                return;
            }
            if (path.equals(BffApplication.EXTERNAL_PREFIX + "bills")) {
                var rows = bills.list(claims.accountId(), intQuery(exchange, "limit", 20))
                    .stream().map(BffBill::toMap).toList();
                sendJson(exchange, 200, BffJson.object(Map.of("bills", rows)));
                return;
            }
            if (path.equals(BffApplication.RECONCILE_PATH)) {
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendJson(exchange, 405, BffJson.error("METHOD_NOT_ALLOWED",
                        "对账端点只接受 POST"));
                    return;
                }
                alerts.reconcileTimeouts();
                var result = billing.reconcile(claims.accountId());
                alerts.deliverDueAlerts();
                sendJson(exchange, 200, BffJson.object(result.toMap()));
                return;
            }
            // deny-by-default：只有白名单内的 Agent 路由才允许透传。
            // 未命中与"不存在"同样返回 404，避免暴露运维端点/做端点枚举；
            // 这条检查在鉴权+限流之后、mint 内部 JWT 之前，被拒请求不会打到 Agent。
            String internalPath = BffApplication.INTERNAL_PREFIX
                + path.substring(BffApplication.EXTERNAL_PREFIX.length());
            if (!BffProxyRoutes.permits(exchange.getRequestMethod(), internalPath)) {
                sendJson(exchange, 404, BffJson.error("NOT_FOUND", "not_found"));
                return;
            }
            String internal = BffJwt.mint(config.agentJwtSecret(), config.agentIssuer(),
                config.agentAudience(), claims.userId(), claims.accountId(), requestId,
                Instant.now(), 60);
        BffProxy.forward(exchange, config, internal, requestId, claims, billing);
    }

    private static java.util.Map<String, Object> hostProfile() {
        var auth = new LinkedHashMap<String, Object>();
        auth.put("mode", "bearer");
        auth.put("login", BffApplication.LOGIN_PATH);
        auth.put("refresh", BffApplication.REFRESH_PATH);
        auth.put("logout", BffApplication.LOGOUT_PATH);
        auth.put("me", BffApplication.ME_PATH);
        var sse = new LinkedHashMap<String, Object>();
        sse.put("events", BffApplication.EXTERNAL_PREFIX + "sessions/{id}/events");
        sse.put("auth", "bearer");
        var limits = new LinkedHashMap<String, Object>();
        limits.put("maxDiagnosisCodes", 5);
        var server = new LinkedHashMap<String, Object>();
        server.put("version", "0.2.1");
        var out = new LinkedHashMap<String, Object>();
        out.put("schemaVersion", 1);
        out.put("host", "cloud");
        out.put("apiBase", BffApplication.EXTERNAL_PREFIX.substring(0,
            BffApplication.EXTERNAL_PREFIX.length() - 1));
        out.put("auth", auth);
        out.put("sse", sse);
        out.put("capabilities", java.util.List.of(
            "chat", "diagnosis", "data", "reports", "sectors", "watchlist",
            "portfolio", "scheduler", "memory", "profile", "metrics",
            "content_index", "wallet", "billing"));
        out.put("limits", limits);
        out.put("server", server);
        return out;
    }

    private void handleTopups(HttpExchange exchange, BffJwt.Claims claims) throws IOException {
        if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            var rows = topupService.list(claims.accountId(), intQuery(exchange, "limit", 20))
                .stream().map(BffTopup::toMap).toList();
            sendJson(exchange, 200, BffJson.object(Map.of("topups", rows)));
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, BffJson.error("METHOD_NOT_ALLOWED", "只支持 GET/POST"));
            return;
        }
        String body = BffBodies.readUtf8(exchange);
        var fields = BffJson.scalarFields(body);
        try {
            var topup = topupService.create(claims.accountId(),
                new BigDecimal(fields.getOrDefault("amount", "")), fields.get("idempotencyKey"),
                fields.getOrDefault("provider", "generic"), fields.get("channel"));
            var out = new LinkedHashMap<String, Object>(topup.toMap());
            if (topup.payUrl() == null && !config.paymentUrl().isBlank()) {
                out.put("paymentUrl", config.paymentUrl());
            }
            sendJson(exchange, 201, BffJson.object(out));
        } catch (NumberFormatException e) {
            sendJson(exchange, 400, BffJson.error("INVALID_AMOUNT", "amount 不是合法金额"));
        } catch (BffPaymentException e) {
            sendJson(exchange, e.status(), BffJson.error(e.code(), e.getMessage()));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, BffJson.error("INVALID_REQUEST", e.getMessage()));
        }
    }

    private void handleRefund(HttpExchange exchange, BffJwt.Claims claims, String path)
            throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, BffJson.error("METHOD_NOT_ALLOWED", "退款只接受 POST"));
            return;
        }
        String prefix = BffApplication.EXTERNAL_PREFIX + "bills/";
        String billId = path.substring(prefix.length(), path.length() - "/refund".length());
        String approval = exchange.getRequestHeaders().getFirst("X-BFF-Refund-Approval");
        try {
            sendJson(exchange, 200, BffJson.object(
                billing.refund(claims.accountId(), billId, approval).toMap()));
        } catch (BffBillingService.RefundException e) {
            sendJson(exchange, e.status, BffJson.error(e.code, e.getMessage()));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 404, BffJson.error("BILL_NOT_FOUND", e.getMessage()));
        }
    }

    private void handleProviderCallback(HttpExchange exchange, String provider) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, BffJson.error("METHOD_NOT_ALLOWED", "回调只接受 POST"));
            return;
        }
        String p = provider == null ? "" : provider.strip().toLowerCase(java.util.Locale.ROOT);
        if (paymentProviders == null) {
            sendJson(exchange, 503, BffJson.error("PAYMENT_PROVIDER_UNAVAILABLE", "支付渠道未装配"));
            return;
        }
        var gateway = paymentProviders.enabled(p).orElse(null);
        if (gateway == null) {
            sendJson(exchange, 503, BffJson.error("PAYMENT_PROVIDER_DISABLED", p + " 支付未配置"));
            return;
        }
        String body = BffBodies.readUtf8(exchange);
        try {
            Map<String, String> headers = new java.util.LinkedHashMap<>();
            exchange.getRequestHeaders().forEach((k, v) ->
                headers.put(k, v == null || v.isEmpty() ? "" : v.get(0)));
            Map<String, String> form = form(body);
            BffPaymentProvider.Notification n = gateway.verify(headers, body, form);
            if (n == null || n.orderId() == null || n.orderId().isBlank()) {
                throw new BffPaymentException(400, "INVALID_CALLBACK", "回调缺少订单号");
            }
            if ("SUCCESS".equalsIgnoreCase(n.status()) || "PAID".equalsIgnoreCase(n.status())) {
                // 渠道回调必须带金额比对：通知金额 != 订单金额 → 400，不入账、不改状态。
                topupService.markPaid(n.orderId(), n.eventId(), n.amount());
            } else if ("FAILED".equalsIgnoreCase(n.status())
                    || "CANCELLED".equalsIgnoreCase(n.status())) {
                topupService.markFailed(n.orderId());
            }
            if ("alipay".equals(p)) {
                sendText(exchange, 200, "success");
            } else {
                sendJson(exchange, 200, "{\"code\":\"SUCCESS\",\"message\":\"成功\"}");
            }
        } catch (BffPaymentException e) {
            if ("alipay".equals(p)) sendText(exchange, 400, "failure");
            else sendJson(exchange, e.status(), BffJson.error(e.code(), e.getMessage()));
        } catch (IllegalArgumentException e) {
            if ("alipay".equals(p)) sendText(exchange, 400, "failure");
            else sendJson(exchange, 404, BffJson.error("TOPUP_NOT_FOUND", e.getMessage()));
        } catch (RuntimeException e) {
            if ("alipay".equals(p)) sendText(exchange, 400, "failure");
            else sendJson(exchange, 400, BffJson.error("CALLBACK_FAILED", e.getMessage()));
        }
    }

    private static Map<String, String> form(String body) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        if (body == null || body.isBlank()) return out;
        for (String pair : body.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            out.put(java.net.URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    private void handleTopupRefund(HttpExchange exchange, BffJwt.Claims claims, String path)
            throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, BffJson.error("METHOD_NOT_ALLOWED", "退款只接受 POST"));
            return;
        }
        String prefix = BffApplication.EXTERNAL_PREFIX + "wallet/topups/";
        String id = path.substring(prefix.length(), path.length() - "/refund".length());
        String body = BffBodies.readUtf8(exchange);
        String reason = BffJson.stringFields(body).getOrDefault("reason", "用户申请退款");
        try {
            sendJson(exchange, 200, BffJson.object(
                topupService.refund(claims.accountId(), id, reason).toMap()));
        } catch (BffPaymentException e) {
            sendJson(exchange, e.status(), BffJson.error(e.code(), e.getMessage()));
        }
    }

    private void handleRefundCallback(HttpExchange exchange, String provider) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, BffJson.error("METHOD_NOT_ALLOWED", "失败回调只接受 POST"));
            return;
        }
        String p = provider == null ? "" : provider.strip().toLowerCase(java.util.Locale.ROOT);
        if (!"wechat".equals(p)) {
            sendJson(exchange, 400, BffJson.error("UNSUPPORTED_REFUND_CALLBACK",
                "只有微信支付支持异步退款回调"));
            return;
        }
        if (paymentProviders == null) {
            sendJson(exchange, 503, BffJson.error("PAYMENT_PROVIDER_UNAVAILABLE", "支付渠道未装配"));
            return;
        }
        var gateway = paymentProviders.enabled(p).orElse(null);
        if (gateway == null) {
            sendJson(exchange, 503, BffJson.error("PAYMENT_PROVIDER_DISABLED", p + " 支付未配置"));
            return;
        }
        String body = BffBodies.readUtf8(exchange);
        try {
            Map<String, String> headers = new java.util.LinkedHashMap<>();
            exchange.getRequestHeaders().forEach((k, v) ->
                headers.put(k, v == null || v.isEmpty() ? "" : v.get(0)));
            String timestamp = headers.get("Wechatpay-Timestamp");
            if (!BffCallbackGuard.fresh(timestamp, Instant.now().getEpochSecond(),
                    config.paymentCallbackToleranceSeconds())) {
                sendJson(exchange, 401, BffJson.error("REPLAY_REJECTED",
                    "回调时间戳缺失或超出重放窗口"));
                return;
            }
            BffPaymentProvider.RefundNotification n = gateway.verifyRefund(headers, body, form(body));
            String eventId = n.eventId() == null || n.eventId().isBlank()
                ? n.refundNo() : n.eventId();
            if (eventId == null || eventId.isBlank()) {
                sendJson(exchange, 400, BffJson.error("INVALID_CALLBACK", "回调缺少事件号"));
                return;
            }
            var claim = paymentEvents.claim(p, eventId, "refund");
            if (claim.claim() == BffPaymentEventPort.Claim.PROCESSED) {
                sendJson(exchange, 200, "{\"code\":\"SUCCESS\",\"message\":\"重复回调已处理\"}");
                return;
            }
            if (claim.claim() == BffPaymentEventPort.Claim.IN_PROGRESS) {
                sendJson(exchange, 500, BffJson.error("CALLBACK_IN_PROGRESS",
                    "同一退款回调正在处理，请稍后重试"));
                return;
            }
            try {
                topupService.completeRefund(p, n.refundNo(), n.status());
                if (!paymentEvents.markProcessed(p, eventId, claim.token())) {
                    // 处理期间 claim 已被接管：本轮副作用已幂等完成，但不能覆盖新 claim；
                    // 返回可重试错误，等新请求完成或 TTL 后由渠道重试重新收口。
                    sendJson(exchange, 500, BffJson.error("CALLBACK_IN_PROGRESS",
                        "同一退款回调已由其他请求接管，请稍后重试"));
                    return;
                }
            } catch (Exception e) {
                paymentEvents.release(p, eventId, claim.token());
                if (e instanceof RuntimeException re) throw re;
                if (e instanceof IOException io) throw io;
                throw new IllegalStateException(e);
            }
            sendJson(exchange, 200, "{\"code\":\"SUCCESS\",\"message\":\"成功\"}");
        } catch (BffPaymentException e) {
            sendJson(exchange, e.status(), BffJson.error(e.code(), e.getMessage()));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 404, BffJson.error("REFUND_NOT_FOUND", e.getMessage()));
        }
    }

    /** 运营人工对账：内部密钥保护，可按订单/退款号查询渠道，或显式确认结果。 */
    private void handleRefundReconcile(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, BffJson.error("METHOD_NOT_ALLOWED",
                "人工对账只接受 POST"));
            return;
        }
        String expected = config.refundReconcileSecret();
        if (expected == null || expected.length() < 32) {
            sendJson(exchange, 503, BffJson.error("REFUND_RECONCILE_DISABLED",
                "未配置 BFF_REFUND_RECONCILE_SECRET（至少 32 字符）"));
            return;
        }
        String provided = exchange.getRequestHeaders()
            .getFirst("X-BFF-Refund-Reconcile-Secret");
        if (provided == null || !java.security.MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.strip().getBytes(StandardCharsets.UTF_8))) {
            sendJson(exchange, 401, BffJson.error("UNAUTHORIZED",
                "人工对账密钥无效"));
            return;
        }
        String body = BffBodies.readUtf8(exchange);
        var fields = BffJson.stringFields(body);
        try {
            var topup = topupService.manualReconcile(fields.get("topupId"),
                fields.get("refundRef"), fields.get("status"));
            sendJson(exchange, 200, BffJson.object(topup.toMap()));
        } catch (BffPaymentException e) {
            sendJson(exchange, e.status(), BffJson.error(e.code(), e.getMessage()));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, BffJson.error("INVALID_REQUEST", e.getMessage()));
        } catch (RuntimeException e) {
            sendJson(exchange, 502, BffJson.error("REFUND_RECONCILE_FAILED",
                e.getMessage() == null ? "退款对账失败" : e.getMessage()));
        }
    }

    private void handlePaymentCallback(HttpExchange exchange) throws IOException {
        if (config.paymentCallbackSecret().length() < 32) {
            sendJson(exchange, 503, BffJson.error("PAYMENT_CALLBACK_NOT_CONFIGURED",
                "支付回调未配置 BFF_PAYMENT_CALLBACK_SECRET"));
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, BffJson.error("METHOD_NOT_ALLOWED", "回调只接受 POST"));
            return;
        }
        String body = BffBodies.readUtf8(exchange);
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
                String amountText = fields.get("amount");
                if (amountText == null || amountText.isBlank()) {
                    sendJson(exchange, 400, BffJson.error("INVALID_REQUEST",
                        "PAID 回调缺少 amount"));
                    return;
                }
                BigDecimal amount;
                try {
                    amount = new BigDecimal(amountText.strip());
                } catch (NumberFormatException e) {
                    sendJson(exchange, 400, BffJson.error("INVALID_REQUEST",
                        "amount 不是合法数字: " + amountText));
                    return;
                }
                topup = topupService.markPaid(id, fields.get("providerRef"), amount);
            } else if ("FAILED".equalsIgnoreCase(fields.getOrDefault("status", ""))) {
                topup = topupService.markFailed(id);
            } else {
                sendJson(exchange, 400, BffJson.error("INVALID_REQUEST", "status 只支持 PAID/FAILED"));
                return;
            }
            sendJson(exchange, 200, BffJson.object(topup.toMap()));
        } catch (BffPaymentException e) {
            sendJson(exchange, e.status(), BffJson.error(e.code(), e.getMessage()));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 404, BffJson.error("TOPUP_NOT_FOUND", e.getMessage()));
        }
    }

    private void handleAuth(HttpExchange exchange, String path) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, BffJson.error("METHOD_NOT_ALLOWED", "认证端点只接受 POST"));
            return;
        }
        String body = BffBodies.readUtf8(exchange);
        var fields = BffJson.stringFields(body);
        try {
            if (path.equals(BffApplication.LOGIN_PATH)) {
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
            if (path.equals(BffApplication.REFRESH_PATH)) {
                sendJson(exchange, 200, auth.refresh(required(fields, "refreshToken")).toJson());
                return;
            }
            sendJson(exchange, 200, BffJson.object(
                Map.of("revoked", auth.logout(required(fields, "refreshToken")))));
        } catch (BffJson.MissingField e) {
            sendJson(exchange, 400, BffJson.error("INVALID_REQUEST", e.getMessage()));
        } catch (BffAuthService.AuthException e) {
            sendJson(exchange, e.status, BffJson.error(e.code, e.getMessage()));
        }
    }

    private static String required(Map<String, String> fields, String key)
            throws BffJson.MissingField {
        String value = fields.get(key);
        if (value == null || value.isBlank()) throw new BffJson.MissingField("缺少 " + key);
        return value;
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        BffApplication.send(exchange, status, "application/json",
            json.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendText(HttpExchange exchange, int status, String text) throws IOException {
        BffApplication.send(exchange, status, "text/plain; charset=utf-8",
            text.getBytes(StandardCharsets.UTF_8));
    }

    private static int intQuery(HttpExchange exchange, String key, int fallback) {
        String raw = exchange.getRequestURI().getQuery();
        if (raw == null) return fallback;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0 || !key.equals(pair.substring(0, eq))) continue;
            try { return Integer.parseInt(pair.substring(eq + 1)); }
            catch (NumberFormatException e) { return fallback; }
        }
        return fallback;
    }

    private static String bearer(String authorization) {
        if (authorization == null) return "";
        String value = authorization.strip();
        if (!value.regionMatches(true, 0, "Bearer ", 0, 7)) return "";
        return value.substring(7).strip();
    }

    private static String json(String k1, String v1, String k2, String v2) {
        return "{\"" + k1 + "\":\"" + escape(v1) + "\",\""
            + k2 + "\":\"" + escape(v2) + "\"}";
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
