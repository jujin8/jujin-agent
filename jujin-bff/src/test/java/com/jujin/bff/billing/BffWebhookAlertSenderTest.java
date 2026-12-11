package com.jujin.bff.billing;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 告警 Webhook 的响应契约回归。
 *
 * <p>缺陷背景：企业微信/钉钉/飞书在 HTTP 200 下用 errcode/code 表达失败
 * （93000 / 300005 / 19001 等）。旧实现只看 2xx 就判 SENT，导致
 * {@code BffBillAlertService} 永不重试。这里用本地 HttpServer 冒充厂商域名，
 * 锁定"200 + 非 0 → FAILED"。
 */
class BffWebhookAlertSenderTest {

    private final List<HttpServer> servers = new ArrayList<>();

    @AfterEach
    void stopServers() {
        for (var s : servers) s.stop(0);
        servers.clear();
    }

    private static BffAlertPort.BillAlert alert() {
        return new BffAlertPort.BillAlert("turn-1", "acct-1", 90, "reconcile timeout",
            Instant.parse("2026-12-11T00:00:00Z"));
    }

    /** 起一个本地 server，固定返回 status + body，返回其 URL。 */
    private String server(int status, String body) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        servers.add(server);
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
    }

    /** 生产构造 = 按 URL host 判厂商；测试用 override 指向本地 server。 */
    private BffWebhookAlertSender sender(String url, String vendorHost) {
        return new BffWebhookAlertSender(
            new BffAlertSettings(url, "", 60), HttpClient.newHttpClient(), vendorHost);
    }

    private BffAlertPort.Delivery send(String url, String vendorHost) {
        return sender(url, vendorHost).send(alert());
    }

    // ── 厂商：HTTP 200 + 非 0 → 必须 FAILED ──────────────────────

    @Test
    void wechatNonZeroErrcodeIsFailed() throws Exception {
        var url = server(200, "{\"errcode\":93000,\"errmsg\":\"invalid webhook url\"}");
        var d = send(url, "qyapi.weixin.qq.com");
        assertEquals(BffAlertPort.Status.FAILED, d.status());
        assertTrue(d.detail().contains("93000"), d.detail());
        assertTrue(d.detail().contains("invalid webhook url"), d.detail());
    }

    @Test
    void dingtalkNonZeroErrcodeIsFailed() throws Exception {
        var url = server(200, "{\"errcode\":300005,\"errmsg\":\"token is not exist\"}");
        var d = send(url, "oapi.dingtalk.com");
        assertEquals(BffAlertPort.Status.FAILED, d.status());
        assertTrue(d.detail().contains("300005"), d.detail());
        assertTrue(d.detail().contains("token is not exist"), d.detail());
    }

    @Test
    void feishuNonZeroCodeIsFailed() throws Exception {
        var url = server(200, "{\"code\":19001,\"msg\":\"param invalid: webhook token not found\"}");
        var d = send(url, "open.feishu.cn");
        assertEquals(BffAlertPort.Status.FAILED, d.status());
        assertTrue(d.detail().contains("19001"), d.detail());
        assertTrue(d.detail().contains("param invalid"), d.detail());
    }

    @Test
    void larksuiteNonZeroCodeIsFailed() throws Exception {
        var url = server(200, "{\"code\":19002,\"msg\":\"sign match fail\"}");
        var d = send(url, "open.larksuite.com");
        assertEquals(BffAlertPort.Status.FAILED, d.status());
        assertTrue(d.detail().contains("19002"), d.detail());
    }

    // ── 厂商：HTTP 200 + 0 → SENT ───────────────────────────────

    @Test
    void wechatZeroErrcodeIsSent() throws Exception {
        var url = server(200, "{\"errcode\":0,\"errmsg\":\"ok\"}");
        assertEquals(BffAlertPort.Status.SENT, send(url, "qyapi.weixin.qq.com").status());
    }

    @Test
    void dingtalkZeroErrcodeIsSent() throws Exception {
        var url = server(200, "{\"errcode\":0,\"errmsg\":\"ok\"}");
        assertEquals(BffAlertPort.Status.SENT, send(url, "oapi.dingtalk.com").status());
    }

    @Test
    void feishuZeroCodeIsSent() throws Exception {
        var url = server(200, "{\"code\":0,\"msg\":\"success\",\"data\":{}}");
        assertEquals(BffAlertPort.Status.SENT, send(url, "open.feishu.cn").status());
    }

    // ── 通用 receiver：保持只看 HTTP 2xx ────────────────────────

    @Test
    void genericReceiverAcceptsAnyJsonOn200() throws Exception {
        var url = server(200, "{\"errcode\":93000,\"code\":19001,\"note\":\"custom receiver\"}");
        assertEquals(BffAlertPort.Status.SENT, send(url, null).status());
    }

    @Test
    void vendorWithoutAckFieldIsSent() throws Exception {
        // 厂商返回 2xx 但没有 errcode/code：无法判定，保持旧行为（SENT）。
        var url = server(200, "{\"ok\":true}");
        assertEquals(BffAlertPort.Status.SENT, send(url, "qyapi.weixin.qq.com").status());
    }

    // ── 非 2xx / 非法 URL ───────────────────────────────────────

    @Test
    void non2xxIsFailed() throws Exception {
        var url = server(500, "{\"errcode\":0}");
        var d = send(url, null);
        assertEquals(BffAlertPort.Status.FAILED, d.status());
        assertTrue(d.detail().contains("HTTP 500"), d.detail());
    }

    @Test
    void missingHostIsFailedWithoutThrowing() {
        // 旧实现的 NPE 来源：URI.getHost() 为 null 后直接 host.contains(...)。
        var prod = new BffWebhookAlertSender(new BffAlertSettings("http:///webhook", "", 60));
        var d = assertDoesNotThrow(() -> prod.send(alert()));
        assertEquals(BffAlertPort.Status.FAILED, d.status());
        assertTrue(d.detail().contains("host"), d.detail());
    }

    @Test
    void unparsableUrlIsFailedWithoutThrowing() {
        var prod = new BffWebhookAlertSender(new BffAlertSettings("http://bad host/x", "", 60));
        var d = assertDoesNotThrow(() -> prod.send(alert()));
        assertEquals(BffAlertPort.Status.FAILED, d.status());
        assertFalse(d.detail().isBlank());
    }

    @Test
    void nonHttpSchemeIsFailed() {
        var prod = new BffWebhookAlertSender(new BffAlertSettings("ftp://example.com/hook", "", 60));
        var d = prod.send(alert());
        assertEquals(BffAlertPort.Status.FAILED, d.status());
        assertTrue(d.detail().contains("http"), d.detail());
    }

    @Test
    void blankUrlIsSkipped() {
        var prod = new BffWebhookAlertSender(new BffAlertSettings("", "", 60));
        assertEquals(BffAlertPort.Status.SKIPPED, prod.send(alert()).status());
    }

    // ── 失败 detail 脱敏：不能泄露 query 里的 key/token ──────────

    @Test
    void missingHostDetailDoesNotLeakToken() {
        var prod = new BffWebhookAlertSender(
            new BffAlertSettings("http:///webhook?key=SECRET-TOKEN-123", "", 60));
        var d = prod.send(alert());
        assertEquals(BffAlertPort.Status.FAILED, d.status());
        assertFalse(d.detail().contains("SECRET-TOKEN-123"), d.detail());
        assertFalse(d.detail().contains("key="), d.detail());
    }

    @Test
    void badSchemeDetailKeepsOnlyHost() {
        var prod = new BffWebhookAlertSender(
            new BffAlertSettings("ftp://hooks.example.com/services/T000/B000/XXX?token=SECRET-TOKEN-123", "", 60));
        var d = prod.send(alert());
        assertEquals(BffAlertPort.Status.FAILED, d.status());
        assertTrue(d.detail().contains("hooks.example.com"), d.detail());
        assertFalse(d.detail().contains("SECRET-TOKEN-123"), d.detail());
        assertFalse(d.detail().contains("token="), d.detail());
        assertFalse(d.detail().contains("/services/"), d.detail());
    }

    @Test
    void unparsableUrlDetailDoesNotLeakToken() {
        var prod = new BffWebhookAlertSender(
            new BffAlertSettings("http://bad host/hook?key=SECRET-TOKEN-123", "", 60));
        var d = prod.send(alert());
        assertEquals(BffAlertPort.Status.FAILED, d.status());
        assertFalse(d.detail().contains("SECRET-TOKEN-123"), d.detail());
        assertFalse(d.detail().contains("key="), d.detail());
    }

    // ── BFF_ALERT_WEBHOOK_VENDOR 显式覆盖 ───────────────────────

    @Test
    void vendorFromEnvParsesKnownValuesAndIgnoresGarbage() {
        assertEquals(BffWebhookAlertSender.Vendor.WECHAT,
            BffWebhookAlertSender.vendorFromEnv(java.util.Map.of("BFF_ALERT_WEBHOOK_VENDOR", "wechat")));
        assertEquals(BffWebhookAlertSender.Vendor.DINGTALK,
            BffWebhookAlertSender.vendorFromEnv(java.util.Map.of("BFF_ALERT_WEBHOOK_VENDOR", " DingTalk ")));
        assertEquals(BffWebhookAlertSender.Vendor.FEISHU,
            BffWebhookAlertSender.vendorFromEnv(java.util.Map.of("BFF_ALERT_WEBHOOK_VENDOR", "feishu")));
        assertEquals(BffWebhookAlertSender.Vendor.GENERIC,
            BffWebhookAlertSender.vendorFromEnv(java.util.Map.of("BFF_ALERT_WEBHOOK_VENDOR", "generic")));
        assertNull(BffWebhookAlertSender.vendorFromEnv(java.util.Map.of()));
        assertNull(BffWebhookAlertSender.vendorFromEnv(
            java.util.Map.of("BFF_ALERT_WEBHOOK_VENDOR", "unknown-vendor")));
        assertNull(BffWebhookAlertSender.vendorFromEnv(null));
    }

    @Test
    void explicitVendorOverridesGenericHostDetection() throws Exception {
        // 反代域名 + 显式 wechat：响应按 errcode 判定，非 0 → FAILED。
        var url = server(200, "{\"errcode\":93000,\"errmsg\":\"invalid webhook url\"}");
        var sender = new BffWebhookAlertSender(new BffAlertSettings(url, "", 60),
            HttpClient.newHttpClient(), null, BffWebhookAlertSender.Vendor.WECHAT);
        var d = sender.send(alert());
        assertEquals(BffAlertPort.Status.FAILED, d.status());
        assertTrue(d.detail().contains("93000"), d.detail());
    }

    @Test
    void explicitGenericVendorIgnoresErrcodeOnVendorHost() throws Exception {
        // 显式 generic 优先于厂商 host：保持只看 HTTP 2xx。
        var url = server(200, "{\"errcode\":93000,\"errmsg\":\"whatever\"}");
        var sender = new BffWebhookAlertSender(new BffAlertSettings(url, "", 60),
            HttpClient.newHttpClient(), "qyapi.weixin.qq.com", BffWebhookAlertSender.Vendor.GENERIC);
        assertEquals(BffAlertPort.Status.SENT, sender.send(alert()).status());
    }

    // ── 失败 detail 二次脱敏：厂商 errmsg / 非 2xx body / 异常消息 ──

    @Test
    void vendorErrmsgEchoingWebhookUrlIsRedacted() throws Exception {
        var url = server(200, "{\"errcode\":93000,\"errmsg\":\"invalid url "
            + "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=SECRET-KEY-1&token=SECRET-2\"}");
        var d = send(url, "qyapi.weixin.qq.com");
        assertEquals(BffAlertPort.Status.FAILED, d.status());
        assertFalse(d.detail().contains("SECRET-KEY-1"), d.detail());
        assertFalse(d.detail().contains("SECRET-2"), d.detail());
        assertTrue(d.detail().contains("key=***"), d.detail());
        assertTrue(d.detail().contains("token=***"), d.detail());
        assertTrue(d.detail().contains("93000"), d.detail());
    }

    @Test
    void non2xxBodyEchoingWebhookUrlIsRedacted() throws Exception {
        var url = server(502, "{\"error\":\"upstream failed for "
            + "https://hooks.example.com/send?access_token=SECRET-TOKEN-9&sign=SECRET-SIGN-9\"}");
        var d = send(url, null);
        assertEquals(BffAlertPort.Status.FAILED, d.status());
        assertTrue(d.detail().contains("HTTP 502"), d.detail());
        assertFalse(d.detail().contains("SECRET-TOKEN-9"), d.detail());
        assertFalse(d.detail().contains("SECRET-SIGN-9"), d.detail());
        assertTrue(d.detail().contains("access_token=***"), d.detail());
        assertTrue(d.detail().contains("sign=***"), d.detail());
    }

    @Test
    void exceptionMessageIsRedacted() {
        // 连接异常可能回显目标 URL（含 query key）；异常分支必须走同一套 redact。
        var text = BffWebhookAlertSender.redact(
            "connect to https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=SECRET-KEY-9 failed");
        assertFalse(text.contains("SECRET-KEY-9"));
        assertTrue(text.contains("key=***"), text);
    }

    @Test
    void jsonSecretFieldsAreRedacted() {
        var text = BffWebhookAlertSender.redact(
            "{\"token\":\"SECRET-T\",\"errcode\":93000,\"detail\":\"secret=SECRET-S\"}");
        assertFalse(text.contains("SECRET-T"), text);
        assertFalse(text.contains("SECRET-S"), text);
        assertTrue(text.contains("\"token\":\"***\""), text);
        assertTrue(text.contains("secret=***"), text);
        assertTrue(text.contains("93000"), "非敏感错误码必须保留: " + text);
    }

    @Test
    void redactLeavesNullOrBenignTextAlone() {
        assertEquals("", BffWebhookAlertSender.redact(null));
        assertEquals("HTTP 500: server error",
            BffWebhookAlertSender.redact("HTTP 500: server error"));
    }
}
