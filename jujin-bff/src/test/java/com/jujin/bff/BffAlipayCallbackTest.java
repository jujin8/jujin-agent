package com.jujin.bff;

import com.alipay.api.internal.util.AlipaySignature;
import com.jujin.bff.http.BffApplication;
import com.jujin.bff.json.BffJson;
import com.jujin.bff.storage.postgres.BffPostgresUserStore;
import com.jujin.bff.storage.postgres.BffPostgresWalletStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 用真实 Alipay RSA2 签名验证 BFF 的支付宝异步通知链路（不访问真实网关）。 */
class BffAlipayCallbackTest {

    private static final String USER_SECRET = "u".repeat(32);
    private static final String AGENT_SECRET = "a".repeat(32);
    private static final String APP_ID = "2021000000000000";

    private String privatePem;
    private String publicPem;

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
        KeyPair pair = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        privatePem = Base64.getEncoder().encodeToString(
            ((RSAPrivateKey) pair.getPrivate()).getEncoded());
        publicPem = Base64.getEncoder().encodeToString(
            ((RSAPublicKey) pair.getPublic()).getEncoded());
        System.setProperty("BFF_ALIPAY_APP_ID", APP_ID);
        System.setProperty("BFF_ALIPAY_PRIVATE_KEY", privatePem);
        System.setProperty("BFF_ALIPAY_PUBLIC_KEY", publicPem);
        System.setProperty("BFF_ALIPAY_GATEWAY", "http://127.0.0.1:1/gateway.do");
    }

    @AfterEach
    void clearAlipayProperties() {
        System.clearProperty("BFF_ALIPAY_APP_ID");
        System.clearProperty("BFF_ALIPAY_PRIVATE_KEY");
        System.clearProperty("BFF_ALIPAY_PUBLIC_KEY");
        System.clearProperty("BFF_ALIPAY_GATEWAY");
    }

    private BffApplication.Config config() {
        return new BffApplication.Config("http://127.0.0.1:1", USER_SECRET,
            "jujin-users", "jujin-bff", AGENT_SECRET, "jujin-bff", "jujin-agent",
            120, Duration.ofSeconds(5), 900, 3600, 120,
            "", "", 0, 300, 24, new BigDecimal("10.00"), "", "",
            BffTestPg.url(), BffTestPg.user(), BffTestPg.password(), 0);
    }

    private static HttpResponse<String> post(int port, String path, String body,
                                             String contentType) throws Exception {
        return HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void signedAlipayNotificationCreditsWalletAndDuplicateIsIdempotent() throws Exception {
        new BffPostgresUserStore(BffTestPg.pg())
            .add("alice", "u1", "acct-1", "secret-1");
        var bff = BffApplication.start(0, config());
        try {
            int port = bff.getAddress().getPort();
            var login = post(port, "/bff/v1/auth/login",
                "{\"username\":\"alice\",\"password\":\"secret-1\"}", "application/json");
            assertEquals(200, login.statusCode(), login.body());
            String access = BffJson.stringFields(login.body()).get("accessToken");
            assertNotNull(access);

            var topup = post(port, "/bff/v1/wallet/topups",
                "{\"amount\":\"5.00\",\"idempotencyKey\":\"alipay-callback-1\"}",
                "application/json", access);
            assertEquals(201, topup.statusCode(), topup.body());
            String topupId = BffJson.stringFields(topup.body()).get("id");

            var form = new LinkedHashMap<String, String>();
            form.put("app_id", APP_ID);
            form.put("out_trade_no", topupId);
            form.put("trade_no", "2026121122000000000001");
            form.put("trade_status", "TRADE_SUCCESS");
            form.put("total_amount", "5.00");
            form.put("notify_id", "notify-alipay-1");
            form.put("notify_type", "trade_status_sync");
            form.put("gmt_payment", "2026-12-11 14:00:00");
            form.put("timestamp", java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai")).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            String content = AlipaySignature.getSignCheckContentV1(form);
            String sign = AlipaySignature.rsaSign(content, privatePem, "UTF-8", "RSA2");
            form.put("sign", sign);
            form.put("sign_type", "RSA2");

            var callback = post(port, "/bff/v1/payments/callback/alipay",
                encoded(form), "application/x-www-form-urlencoded");
            assertEquals(200, callback.statusCode(), callback.body());
            assertEquals("success", callback.body());
            assertEquals(0, new BigDecimal("5.00").compareTo(
                new BffPostgresWalletStore(BffTestPg.pg()).wallet("acct-1").balance()));

            var duplicate = post(port, "/bff/v1/payments/callback/alipay",
                encoded(form), "application/x-www-form-urlencoded");
            assertEquals(200, duplicate.statusCode(), duplicate.body());
            assertEquals("success", duplicate.body());
            assertEquals(0, new BigDecimal("5.00").compareTo(
                new BffPostgresWalletStore(BffTestPg.pg()).wallet("acct-1").balance()),
                "重复通知不能重复入账");

            var tampered = new LinkedHashMap<>(form);
            tampered.put("total_amount", "500.00");
            var rejected = post(port, "/bff/v1/payments/callback/alipay",
                encoded(tampered), "application/x-www-form-urlencoded");
            assertEquals(400, rejected.statusCode(), rejected.body());
            assertEquals("failure", rejected.body());
            assertEquals(0, new BigDecimal("5.00").compareTo(
                new BffPostgresWalletStore(BffTestPg.pg()).wallet("acct-1").balance()),
                "篡改签名后不能入账");
        } finally {
            bff.stop(0);
        }
    }

    /** 已登录用户的 accessToken。 */
    private static String login(int port, String username, String password) throws Exception {
        var login = post(port, "/bff/v1/auth/login",
            "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}",
            "application/json");
        assertEquals(200, login.statusCode(), login.body());
        String access = BffJson.stringFields(login.body()).get("accessToken");
        assertNotNull(access);
        return access;
    }

    /** 创建 generic 充值单，返回 id。 */
    private static String createTopup(int port, String access, String idempotencyKey,
                                      String amount) throws Exception {
        var topup = post(port, "/bff/v1/wallet/topups",
            "{\"amount\":\"" + amount + "\",\"idempotencyKey\":\"" + idempotencyKey + "\"}",
            "application/json", access);
        assertEquals(201, topup.statusCode(), topup.body());
        String topupId = BffJson.stringFields(topup.body()).get("id");
        assertNotNull(topupId);
        return topupId;
    }

    /** 用真实 RSA2 私钥签名的支付宝通知表单（app_id / 金额可定制）。 */
    private String signedFormBody(String topupId, String appId, String totalAmount) throws Exception {
        return signedFormBody(topupId, appId, totalAmount, java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai")).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
    }

    private String signedFormBody(String topupId, String appId, String totalAmount,
                                  String timestamp) throws Exception {
        var form = new LinkedHashMap<String, String>();
        form.put("app_id", appId);
        form.put("out_trade_no", topupId);
        form.put("trade_no", "2026121122000000000002");
        form.put("trade_status", "TRADE_SUCCESS");
        form.put("total_amount", totalAmount);
        form.put("notify_id", "notify-" + topupId);
        form.put("notify_type", "trade_status_sync");
        form.put("gmt_payment", "2026-12-11 14:00:00");
        if (timestamp != null) form.put("timestamp", timestamp);
        String content = AlipaySignature.getSignCheckContentV1(form);
        form.put("sign", AlipaySignature.rsaSign(content, privatePem, "UTF-8", "RSA2"));
        form.put("sign_type", "RSA2");
        return encoded(form);
    }

    @Test
    void staleTimestampIsRejectedAsReplay() throws Exception {
        new BffPostgresUserStore(BffTestPg.pg())
            .add("carol", "u3", "acct-3", "secret-3");
        var bff = BffApplication.start(0, config());
        try {
            int port = bff.getAddress().getPort();
            String access = login(port, "carol", "secret-3");
            String topupId = createTopup(port, access, "alipay-stale-ts", "5.00");

            var callback = post(port, "/bff/v1/payments/callback/alipay",
                signedFormBody(topupId, APP_ID, "5.00", "2026-12-11 00:00:00"),
                "application/x-www-form-urlencoded");
            assertTrue(callback.statusCode() >= 400, callback.body());
            assertEquals(0, BigDecimal.ZERO.compareTo(
                new BffPostgresWalletStore(BffTestPg.pg()).wallet("acct-3").balance()),
                "重放窗口外的通知不能入账");
        } finally {
            bff.stop(0);
        }
    }

    @Test
    void missingTimestampIsRejected() throws Exception {
        new BffPostgresUserStore(BffTestPg.pg())
            .add("dave", "u4", "acct-4", "secret-4");
        var bff = BffApplication.start(0, config());
        try {
            int port = bff.getAddress().getPort();
            String access = login(port, "dave", "secret-4");
            String topupId = createTopup(port, access, "alipay-missing-ts", "5.00");

            var callback = post(port, "/bff/v1/payments/callback/alipay",
                signedFormBody(topupId, APP_ID, "5.00", null),
                "application/x-www-form-urlencoded");
            assertTrue(callback.statusCode() >= 400, callback.body());
            assertEquals(0, BigDecimal.ZERO.compareTo(
                new BffPostgresWalletStore(BffTestPg.pg()).wallet("acct-4").balance()));
        } finally {
            bff.stop(0);
        }
    }

    @Test
    void signedNotificationWithWrongAppIdIsRejectedAndWalletUntouched() throws Exception {
        new BffPostgresUserStore(BffTestPg.pg())
            .add("bob", "u2", "acct-2", "secret-2");
        var bff = BffApplication.start(0, config());
        try {
            int port = bff.getAddress().getPort();
            String access = login(port, "bob", "secret-2");
            String topupId = createTopup(port, access, "alipay-app-id-mismatch", "5.00");

            // 签名正确，但 app_id 不是本商户配置的应用。
            var callback = post(port, "/bff/v1/payments/callback/alipay",
                signedFormBody(topupId, "2021999999999999", "5.00"),
                "application/x-www-form-urlencoded");
            assertEquals(400, callback.statusCode(), callback.body());
            assertEquals("failure", callback.body());
            assertEquals(0, BigDecimal.ZERO.compareTo(
                new BffPostgresWalletStore(BffTestPg.pg()).wallet("acct-2").balance()),
                "app_id 不匹配不能入账");
            assertEquals(com.jujin.bff.model.BffTopup.Status.PENDING,
                new com.jujin.bff.storage.postgres.BffPostgresTopupStore(BffTestPg.pg())
                    .find(topupId).orElseThrow().status(),
                "app_id 不匹配不能推进订单");
        } finally {
            bff.stop(0);
        }
    }

    @Test
    void signedNotificationWithWrongAmountIsRejectedAndOrderStaysPending() throws Exception {
        new BffPostgresUserStore(BffTestPg.pg())
            .add("carol", "u3", "acct-3", "secret-3");
        var bff = BffApplication.start(0, config());
        try {
            int port = bff.getAddress().getPort();
            String access = login(port, "carol", "secret-3");
            String topupId = createTopup(port, access, "alipay-amount-mismatch", "5.00");

            // 签名与 app_id 都对，只有金额不一致（5.01 != 5.00）。
            var callback = post(port, "/bff/v1/payments/callback/alipay",
                signedFormBody(topupId, APP_ID, "5.01"),
                "application/x-www-form-urlencoded");
            assertEquals(400, callback.statusCode(), callback.body());
            assertEquals("failure", callback.body());
            assertEquals(0, BigDecimal.ZERO.compareTo(
                new BffPostgresWalletStore(BffTestPg.pg()).wallet("acct-3").balance()),
                "金额不一致不能入账");
            assertEquals(com.jujin.bff.model.BffTopup.Status.PENDING,
                new com.jujin.bff.storage.postgres.BffPostgresTopupStore(BffTestPg.pg())
                    .find(topupId).orElseThrow().status(),
                "金额不一致订单必须仍为 PENDING");
        } finally {
            bff.stop(0);
        }
    }

    private static HttpResponse<String> post(int port, String path, String body,
                                             String contentType, String token) throws Exception {
        return HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", contentType)
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static String encoded(Map<String, String> form) {
        var out = new StringBuilder();
        for (var e : form.entrySet()) {
            if (!out.isEmpty()) out.append('&');
            out.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                .append('=')
                .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        return out.toString();
    }
}
