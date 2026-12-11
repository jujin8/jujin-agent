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
import java.util.Locale;
import java.util.Map;

/**
 * 账单超时告警的 Webhook 适配。
 *
 * <p>按目标域名自动适配企业微信、钉钉、飞书；其它 URL 发送稳定的自定义 JSON。
 * 未配置 URL 时返回 SKIPPED：告警是旁路，不能因为没配 webhook 阻塞计费。
 * 自定义/飞书请求带 HMAC 签名头；钉钉按官方 timestamp+sign 查询参数。
 */
public final class BffWebhookAlertSender implements BffAlertPort {

    /** 已知厂商对 HTTP 200 的语义各不相同：企业微信/钉钉看 errcode，飞书看 code。 */
    enum Vendor { WECHAT, DINGTALK, FEISHU, GENERIC }

    private final String url;
    private final String secret;
    private final HttpClient http;
    /** 测试注入：让本地 HttpServer 冒充厂商域名；null = 由 URL host 判定（生产）。 */
    private final String vendorHostOverride;
    /** BFF_ALERT_WEBHOOK_VENDOR 显式指定（反代/自定义域名场景）；null = 自动。 */
    private final Vendor explicitVendor;

    public BffWebhookAlertSender(BffAlertSettings config) {
        this(config, HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build(), null, vendorFromEnv(System.getenv()));
    }

    /** 测试用构造：host 由调用方指定，便于指向本地 HttpServer 模拟厂商响应。 */
    BffWebhookAlertSender(BffAlertSettings config, HttpClient http, String vendorHostOverride) {
        this(config, http, vendorHostOverride, null);
    }

    /** 测试用构造：显式厂商优先于 host 判定（null = 自动）。 */
    BffWebhookAlertSender(BffAlertSettings config, HttpClient http, String vendorHostOverride,
                          Vendor explicitVendor) {
        this.url = config.webhookUrl() == null ? "" : config.webhookUrl().strip();
        this.secret = config.webhookSecret() == null ? "" : config.webhookSecret().strip();
        this.http = http;
        this.vendorHostOverride = vendorHostOverride;
        this.explicitVendor = explicitVendor;
    }

    @Override
    public Delivery send(BillAlert alert) {
        if (url.isBlank()) {
            return Delivery.skipped("BFF_ALERT_WEBHOOK_URL 未配置");
        }
        URI endpoint;
        try {
            endpoint = URI.create(url);
        } catch (IllegalArgumentException e) {
            // 解析失败时连 host 都不可信，且原文可能含 webhook key/query —— 一律不输出。
            return Delivery.failed("Webhook URL 非法（无法解析）");
        }
        String scheme = endpoint.getScheme() == null ? "" : endpoint.getScheme().toLowerCase(Locale.ROOT);
        String host = endpoint.getHost();
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return Delivery.failed("Webhook URL 协议必须是 http/https" + hostSuffix(host));
        }
        if (host == null || host.isBlank()) {
            return Delivery.failed("Webhook URL 缺少主机名（host）");
        }
        Vendor vendor = explicitVendor != null ? explicitVendor
            : vendorOf(vendorHostOverride == null ? host : vendorHostOverride);
        try {
            String body = payload(alert, vendor);
            String target = targetWithDingTalkSign(url, secret, vendor);
            var builder = HttpRequest.newBuilder(URI.create(target))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            if (!secret.isBlank()) {
                builder.header("X-JJ-Alert-Signature", "sha256=" + hmac(body));
            }
            var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                return Delivery.failed("HTTP " + response.statusCode() + ": "
                    + oneLine(redact(response.body())));
            }
            return verifyVendorAck(vendor, response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Delivery.failed("interrupted");
        } catch (Exception e) {
            return Delivery.failed(redact(e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private String payload(BillAlert alert, Vendor vendor) {
        String text = "账单对账超时"
            + "\nturnId: " + alert.turnId()
            + "\naccountId: " + alert.accountId()
            + "\n等待: " + alert.waitMinutes() + " 分钟"
            + "\nlastError: " + (alert.lastError() == null ? "" : alert.lastError());
        if (vendor == Vendor.WECHAT || vendor == Vendor.DINGTALK) {
            return BffJson.object(Map.of("msgtype", "text",
                "text", Map.of("content", text)));
        }
        if (vendor == Vendor.FEISHU) {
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

    private static Vendor vendorOf(String host) {
        String h = host == null ? "" : host.toLowerCase(Locale.ROOT);
        if (h.contains("qyapi.weixin.qq.com")) return Vendor.WECHAT;
        if (h.contains("oapi.dingtalk.com")) return Vendor.DINGTALK;
        if (h.contains("open.feishu.cn") || h.contains("open.larksuite.com")) return Vendor.FEISHU;
        return Vendor.GENERIC;
    }

    /** 失败 detail 只允许出现 host —— 绝不带 path/query，避免 webhook key/token 落库或进日志。 */
    private static String hostSuffix(String host) {
        return host == null || host.isBlank() ? "" : "（host=" + host + "）";
    }

    /** query/参数形态的敏感字段：`name=value`（URL、日志、异常消息都可能回显）。 */
    private static final java.util.regex.Pattern SECRET_PARAM = java.util.regex.Pattern.compile(
        "(?i)\\b(key|token|access_token|refresh_token|secret|secret_key|access_key"
            + "|sign|signature|password|passwd|pwd|api_key|apikey|auth)"
            + "=([^&\\s\"'<>]+)");

    /** JSON 形态的敏感字段：`"name":"value"`（厂商响应/异常可能带原始 JSON）。 */
    private static final java.util.regex.Pattern SECRET_JSON = java.util.regex.Pattern.compile(
        "(?i)\"(key|token|access_token|refresh_token|secret|secret_key|access_key"
            + "|sign|signature|password|passwd|pwd|api_key|apikey|auth)\"\\s*:\\s*\"([^\"]*)\"");

    /**
     * 失败 detail 的统一二次脱敏：厂商 errmsg/msg、非 2xx body、异常 message
     * 都可能回显 webhook URL 里的 key/token。保留字段名，值一律替换为 {@code ***}；
     * 只用于失败路径，成功与跳过路径不受影响。
     */
    static String redact(String text) {
        if (text == null) return "";
        String out = SECRET_PARAM.matcher(text).replaceAll(m -> m.group(1) + "=***");
        return SECRET_JSON.matcher(out).replaceAll(m -> "\"" + m.group(1) + "\":\"***\"");
    }

    /**
     * BFF_ALERT_WEBHOOK_VENDOR=wechat|dingtalk|feishu|generic。
     *
     * <p>用于反代/自定义域名：URL host 不是厂商域名、但响应仍是厂商格式时显式指定。
     * 未设置或值非法 → null（保持按 host 自动判定）。非法值不报错：告警是旁路。
     */
    static Vendor vendorFromEnv(Map<String, String> env) {
        String raw = env == null ? null : env.get("BFF_ALERT_WEBHOOK_VENDOR");
        if (raw == null || raw.isBlank()) return null;
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "wechat" -> Vendor.WECHAT;
            case "dingtalk" -> Vendor.DINGTALK;
            case "feishu" -> Vendor.FEISHU;
            case "generic" -> Vendor.GENERIC;
            default -> null;
        };
    }

    /**
     * 厂商 Webhook 的 HTTP 200 **不代表投递成功**：企业微信/钉钉把失败原因放在
     * {@code errcode}，飞书放在 {@code code}。非 0 必须判 FAILED —— 否则
     * {@code BffBillAlertService} 会认为已告警而永不重试。
     *
     * <p>非厂商 URL（自建 receiver）保持只看 HTTP 2xx：响应体是任意 JSON，
     * 不能拿 errcode/code 猜语义。厂商返回 2xx 但响应体缺该字段/不是数字时同样
     * 无法判定，按 2xx 视为 SENT（与旧行为一致）。
     */
    private static Delivery verifyVendorAck(Vendor vendor, String body) {
        String field = switch (vendor) {
            case WECHAT, DINGTALK -> "errcode";
            case FEISHU -> "code";
            case GENERIC -> null;
        };
        if (field == null) return Delivery.sent();
        Map<String, String> fields = BffJson.scalarFields(body);
        String raw = fields.get(field);
        if (raw == null || raw.isBlank()) return Delivery.sent();
        long code;
        try {
            code = Long.parseLong(raw.strip());
        } catch (NumberFormatException e) {
            return Delivery.sent();
        }
        if (code == 0) return Delivery.sent();
        String message = fields.containsKey("errmsg") ? fields.get("errmsg") : fields.get("msg");
        String vendorName = switch (vendor) {
            case WECHAT -> "企业微信";
            case DINGTALK -> "钉钉";
            case FEISHU -> "飞书";
            default -> "webhook";
        };
        return Delivery.failed(vendorName + " " + field + "=" + code
            + (message == null || message.isBlank() ? "" : ": " + oneLine(redact(message))));
    }

    private String hmac(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return java.util.HexFormat.of().formatHex(
            mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static String targetWithDingTalkSign(String raw, String secret, Vendor vendor) throws Exception {
        if (secret.isBlank() || vendor != Vendor.DINGTALK) return raw;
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
