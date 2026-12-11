package com.jujin.bff.billing;

import com.jujin.bff.json.BffJson;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 账单超时告警的 Webhook 适配。
 *
 * <p>按目标域名自动适配企业微信、钉钉、飞书；其它 URL 发送稳定的自定义 JSON。
 * 未配置 URL 时返回 SKIPPED：告警是旁路，不能因为没配 webhook 阻塞计费。
 * 自定义/飞书请求带 HMAC 签名头；钉钉按官方 timestamp+sign 查询参数。
 */
public final class BffWebhookAlertSender implements BffAlertPort {

    private final String url;
    private final String secret;
    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5)).build();

    public BffWebhookAlertSender(BffAlertSettings config) {
        this.url = config.webhookUrl() == null ? "" : config.webhookUrl().strip();
        this.secret = config.webhookSecret() == null ? "" : config.webhookSecret().strip();
    }

    @Override
    public Delivery send(BillAlert alert) {
        if (url.isBlank()) {
            return Delivery.skipped("BFF_ALERT_WEBHOOK_URL 未配置");
        }
        try {
            String body = payload(alert);
            String target = targetWithDingTalkSign(url, secret);
            var builder = HttpRequest.newBuilder(URI.create(target))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            if (!secret.isBlank()) {
                builder.header("X-JJ-Alert-Signature", "sha256=" + hmac(body));
            }
            var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 == 2) return Delivery.sent();
            return Delivery.failed("HTTP " + response.statusCode() + ": "
                + oneLine(response.body()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Delivery.failed("interrupted");
        } catch (Exception e) {
            return Delivery.failed(e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    private String payload(BillAlert alert) {
        String text = "账单对账超时"
            + "\nturnId: " + alert.turnId()
            + "\naccountId: " + alert.accountId()
            + "\n等待: " + alert.waitMinutes() + " 分钟"
            + "\nlastError: " + (alert.lastError() == null ? "" : alert.lastError());
        String host = alertHost();
        if (host.contains("qyapi.weixin.qq.com") || host.contains("oapi.dingtalk.com")) {
            return BffJson.object(Map.of("msgtype", "text",
                "text", Map.of("content", text)));
        }
        if (host.contains("open.feishu.cn") || host.contains("open.larksuite.com")) {
            return BffJson.object(Map.of("msg_type", "text",
                "content", Map.of("text", text)));
        }
        var m = new LinkedHashMap<String, Object>();
        m.put("event", "bill_reconcile_timeout");
        m.put("turnId", alert.turnId());
        m.put("accountId", alert.accountId());
        m.put("waitMinutes", alert.waitMinutes());
        m.put("lastError", alert.lastError());
        m.put("occurredAt", alert.createdAt() == null ? null : alert.createdAt().toString());
        return BffJson.object(m);
    }

    // 这里不需要 alert 对象；保留一个实例方法入口，host 由 URL 决定。
    private String alertHost() {
        try { return URI.create(url).getHost(); }
        catch (RuntimeException e) { return ""; }
    }

    private String hmac(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return java.util.HexFormat.of().formatHex(
            mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static String targetWithDingTalkSign(String raw, String secret) throws Exception {
        String host = URI.create(raw).getHost();
        if (secret.isBlank() || host == null || !host.contains("oapi.dingtalk.com")) return raw;
        long ts = System.currentTimeMillis();
        String signing = ts + "\n" + secret;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sign = java.net.URLEncoder.encode(
            java.util.Base64.getEncoder().encodeToString(
                mac.doFinal(signing.getBytes(StandardCharsets.UTF_8))),
            StandardCharsets.UTF_8);
        return raw + (raw.contains("?") ? "&" : "?") + "timestamp=" + ts + "&sign=" + sign;
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").strip();
        return t.length() <= 160 ? t : t.substring(0, 160) + "…";
    }
}
