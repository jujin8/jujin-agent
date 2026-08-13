package com.jujin.agent.data;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Sends plain-text messages to a WebHook URL (企业微信机器人等).
 * The {@code NOTIFY_WEBHOOK_URL} is injected by the app config provider.
 * Silent on failure — never throws.
 * 传输经 {@link HttpExecutor}（共享连接池 + 超时/重试）。
 */
public final class WebhookClient {

    private final String url;

    @Inject
    public WebhookClient(@Value("${NOTIFY_WEBHOOK_URL:}") String url) {
        this.url = url;
    }

    /** Send a text message. Returns true on success. */
    public boolean send(String message) {
        if (url == null || url.isBlank()) return false;
        try {
            // 企业微信机器人 JSON 格式
            String body = "{\"msgtype\":\"text\",\"text\":{\"content\":\""
                + escape(message) + "\"}}";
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

    private static String escape(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }
}
