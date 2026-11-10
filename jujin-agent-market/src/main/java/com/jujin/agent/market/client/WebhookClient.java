package com.jujin.agent.market.client;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.freeway.commons.json.JsonUtils;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * Sends plain-text messages to a WebHook URL (企业微信机器人等).
 * The {@code NOTIFY_WEBHOOK_URL} is injected by the app config provider.
 * Silent on failure — never throws.
 * 传输经 {@link HttpExecutor}（共享连接池 + 超时/重试）。
 */
public final class WebhookClient {

    private final String url;

    @Inject
    public WebhookClient(@Symbol("${NOTIFY_WEBHOOK_URL:}") String url) {
        this.url = url;
    }

    /** Send a text message. Returns true on success. */
    public boolean send(String message) {
        if (url == null || url.isBlank()) return false;
        try {
            // 企业微信机器人 JSON 格式（经 JsonUtils 构造，转义完备；旧手写拼接漏转 \t\b\f\控制符）
            String body = JsonUtils.stringify(Map.of(
                "msgtype", "text", "text", Map.of("content", message)));
            var req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
            var resp = HttpExecutor.send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }
}
