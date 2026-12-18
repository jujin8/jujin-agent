package com.jujin.bff.http;

import com.jujin.bff.json.BffJson;
import com.jujin.bff.obs.BffLog;
import com.jujin.bff.security.BffJwt;
import com.jujin.bff.security.BffSignature;
import com.jujin.bff.model.BffBill;
import com.jujin.bff.model.BffWalletTransaction;
import com.jujin.bff.model.BffTopup;
import com.jujin.bff.port.BffBillStorePort;
import com.jujin.bff.port.BffWalletStorePort;
import com.jujin.bff.port.BffTopupStorePort;
import com.jujin.bff.port.BffPaymentEventPort;
import com.jujin.bff.port.BffLoginRateLimiterPort;
import com.jujin.bff.port.BffReadinessPort;
import com.jujin.bff.auth.BffAuthService;
import com.jujin.bff.billing.BffBillingClient;
import com.jujin.bff.billing.BffBillingService;
import com.jujin.bff.billing.BffRefundPolicy;
import com.jujin.bff.billing.BffStreamTap;
import com.jujin.bff.billing.BffAlertSettings;
import com.jujin.bff.billing.BffBillAlertService;
import com.jujin.bff.billing.BffWebhookAlertSender;
import com.jujin.bff.billing.BffPaymentSettings;
import com.jujin.bff.billing.payment.BffWechatPayProvider;
import com.jujin.bff.billing.payment.BffAlipayProvider;
import com.jujin.bff.billing.payment.BffPaymentProviderRegistry;
import com.jujin.bff.wallet.BffTopupService;
import com.jujin.bff.storage.BffStorageFactory;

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
    public static final String LOGIN_PATH = EXTERNAL_PREFIX + "auth/login";
    public static final String REFRESH_PATH = EXTERNAL_PREFIX + "auth/refresh";
    public static final String LOGOUT_PATH = EXTERNAL_PREFIX + "auth/logout";
    public static final String ME_PATH = EXTERNAL_PREFIX + "auth/me";
    public static final String RECONCILE_PATH = EXTERNAL_PREFIX + "billing/reconcile";
    public static final String REFUND_RECONCILE_PATH = EXTERNAL_PREFIX + "payments/refunds/reconcile";

    private static final HttpClient UPSTREAM = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();

    private BffApplication() {}

    public record Config(String cloudBase, String userJwtSecret, String userIssuer, String userAudience,
                  String agentJwtSecret, String agentIssuer, String agentAudience,
                  int rateLimitPerMinute, Duration upstreamTimeout,
                  long accessTokenTtlSeconds, long refreshTokenTtlSeconds,
                  int loginRateLimitPerMinute,
                  String paymentCallbackSecret, String paymentUrl,
                  long reconcileIntervalSeconds, long paymentCallbackToleranceSeconds,
                  long refundWindowHours, BigDecimal refundAutoApproveLimit,
                  String refundApprovalSecret, String refundReconcileSecret,
                  String dbUrl, String dbUser, String dbPassword,
                  long refreshTokenCleanupIntervalSeconds) {

        /** 兼容旧测试/嵌入调用：数据库必须在启动前通过环境/部署配置提供。 */
        public Config(String cloudBase, String userJwtSecret, String userIssuer, String userAudience,
               String agentJwtSecret, String agentIssuer, String agentAudience,
               int rateLimitPerMinute, Duration upstreamTimeout) {
            this(cloudBase, userJwtSecret, userIssuer, userAudience,
                agentJwtSecret, agentIssuer, agentAudience, rateLimitPerMinute, upstreamTimeout,
                900, 30L * 24 * 60 * 60, 10, "", "", 0, 300, 24,
                new BigDecimal("10.00"), "", "", "", "", "", 3600);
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
            agentSecret, env("BFF_AGENT_JWT_ISSUER", "jujin-bff"),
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
            env("BFF_REFUND_RECONCILE_SECRET", ""),
            dbUrl, env("BFF_DB_USERNAME", ""),
            env("BFF_DB_PASSWORD", ""),
            Long.parseLong(env("BFF_REFRESH_TOKEN_CLEANUP_INTERVAL_SECONDS", "3600")));
        var runtime = start(port, config);
        Runtime.getRuntime().addShutdownHook(new Thread(runtime::close, "bff-shutdown"));
        BffLog.info("listening", "address", "0.0.0.0:" + port);
    }

    public static BffRuntime start(int port, Config config) throws IOException {
        var server = HttpServer.create(new InetSocketAddress(port), 0);
        var httpExecutor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(httpExecutor);
        var limiter = new RateLimiter(config.rateLimitPerMinute());
        var stats = new BffMaintenanceStats();
        var stores = BffStorageFactory.create(config);
        var refreshTokens = stores.refresh();
        var loginLimiter = stores.loginRate();
        var readiness = stores.readiness();
        var wallets = stores.wallets();
        var bills = stores.bills();
        var topups = stores.topups();
        var paymentEvents = stores.paymentEvents();
        long paymentEventRetentionDays = Long.parseLong(env("BFF_PAYMENT_EVENT_RETENTION_DAYS", "90"));
        long paymentStaleClaimDays = Math.max(1,
            Long.parseLong(env("BFF_PAYMENT_EVENT_STALE_CLAIM_DAYS", "7")));
        var paymentSettings = BffPaymentSettings.fromEnvironment();
        var paymentProviders = new BffPaymentProviderRegistry(
            new BffWechatPayProvider(paymentSettings), new BffAlipayProvider(paymentSettings));
        var topupService = new BffTopupService(topups, wallets, paymentProviders);
        var billingClient = new BffBillingClient(config.cloudBase(), config.agentJwtSecret(),
            config.agentIssuer(), config.agentAudience());
        var billing = new BffBillingService(bills, wallets, billingClient::fetch,
            new BffRefundPolicy(config.refundWindowHours(), config.refundAutoApproveLimit(),
                config.refundApprovalSecret()));
        var alertSettings = BffAlertSettings.fromEnvironment();
        var alertService = new BffBillAlertService(bills,
            new BffWebhookAlertSender(alertSettings), alertSettings);
        var auth = new BffAuthService(
            stores.users(),
            refreshTokens,
            config.userJwtSecret(), config.userIssuer(), config.userAudience(),
            config.accessTokenTtlSeconds());
        var router = new BffHttpRouter(config, limiter, loginLimiter, stats, readiness,
            auth, wallets, bills, billing, topups, topupService, alertService,
            paymentProviders, paymentEvents);
        server.createContext("/", router::handle);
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
                        alertService.reconcileTimeouts();
                        var result = billing.reconcileAll();
                        alertService.deliverDueAlerts();
                        topupService.reconcileRefunds();
                        long durationMs = (System.nanoTime() - started) / 1_000_000;
                        stats.reconcile(result.checked(), result.settled(), result.failed(),
                            result.pending(), durationMs);
                        BffLog.info("maintenance", "job", "reconcile",
                            "durationMs", String.valueOf(durationMs),
                            "checked", String.valueOf(result.checked()),
                            "settled", String.valueOf(result.settled()),
                            "failed", String.valueOf(result.failed()),
                            "pending", String.valueOf(result.pending()));
                    } catch (RuntimeException e) {
                        long durationMs = (System.nanoTime() - started) / 1_000_000;
                        stats.reconcileFailed(durationMs);
                        BffLog.error("maintenance", e, "job", "reconcile_failed",
                            "durationMs", String.valueOf(durationMs));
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
                        int paymentEventsArchived = paymentEventRetentionDays <= 0 ? 0
                            : paymentEvents.archiveProcessedBefore(Instant.now()
                                .minus(Duration.ofDays(paymentEventRetentionDays)));
                        int staleClaimsPurged = paymentEvents.purgeStaleClaimsBefore(
                            Instant.now().minus(Duration.ofDays(paymentStaleClaimDays)));
                        long durationMs = (System.nanoTime() - started) / 1_000_000;
                        stats.cleanup(refreshPurged, loginPurged, durationMs);
                        var snapshot = stats.snapshot();
                        BffLog.info("maintenance", "job", "cleanup",
                            "durationMs", String.valueOf(durationMs),
                            "refreshPurged", String.valueOf(refreshPurged),
                            "loginWindowsPurged", String.valueOf(loginPurged),
                            "paymentEventsArchived", String.valueOf(paymentEventsArchived),
                            "staleClaimsPurged", String.valueOf(staleClaimsPurged),
                            "loginRateLimited", String.valueOf(snapshot.loginRateLimited()),
                            "loginRateUnavailable", String.valueOf(snapshot.loginRateUnavailable()),
                            "cleanupFailures", String.valueOf(snapshot.cleanupFailures()));
                    } catch (Exception e) {
                        long durationMs = (System.nanoTime() - started) / 1_000_000;
                        stats.cleanupFailed(durationMs);
                        BffLog.error("maintenance", e, "job", "cleanup_failed",
                            "durationMs", String.valueOf(durationMs),
                            "cleanupFailures", String.valueOf(stats.snapshot().cleanupFailures()));
                    }
                }, seconds, seconds, TimeUnit.SECONDS);
            }
        }
        return new BffRuntime(server, httpExecutor, scheduler, stores.closeable());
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

    static void send(HttpExchange exchange, int status, String contentType, byte[] body)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    /** 每账户每分钟固定窗口；limit<=0 关闭。 */
    public static final class RateLimiter {
        private final int limit;
        private final Map<String, ArrayDeque<Long>> windows = new ConcurrentHashMap<>();

        public RateLimiter(int limit) { this.limit = limit; }

        public boolean allow(String accountId) {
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
