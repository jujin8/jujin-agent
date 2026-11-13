package com.jujin.agent.cloud;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * cloud 侧的 gateway token 取用口。
 *
 * <p>BFF 内部端点用服务 key 签发短时 token；agent 不持有供应商 key，
 * 只把它透传给 Token Gateway。BFF URL/key 未配置时返回空串。
 */
public final class CloudGatewayTokenClient {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(CloudGatewayTokenClient.class);

    private final String baseUrl;
    private final String internalKey;
    private final HttpClient http;

    @Inject
    public CloudGatewayTokenClient(
            @Symbol("${agent.cloud.bff.url:}") String baseUrl,
            @Symbol("${agent.cloud.bff.internal-key:}") String internalKey) {
        this.baseUrl = normalize(baseUrl);
        this.internalKey = internalKey == null ? "" : internalKey.strip();
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    public boolean enabled() {
        return !baseUrl.isBlank() && !internalKey.isBlank();
    }

    public record Token(String value, long expiresInSeconds) { }

    public String fetch(String accountId, String source) {
        return fetchToken(accountId, source).value();
    }

    public Token fetchToken(String accountId, String source) {
        if (!enabled() || accountId == null || accountId.isBlank()) return new Token("", 0);
        String body = JsonUtils.toJson(Map.of("source",
            source == null || source.isBlank() ? "chat" : source));
        var request = HttpRequest.newBuilder(URI.create(baseUrl
                + "/internal/v1/accounts/" + accountId + "/gateway-token"))
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json")
            .header("X-BFF-Internal-Key", internalKey)
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                LOG.warn("BFF gateway-token returned HTTP {} for account {}",
                    response.statusCode(), accountId);
                return new Token("", 0);
            }
            JsonObject json = JsonUtils.parseObject(response.body());
            String token = json == null ? null : json.getString("token");
            long expires = json == null || json.getLong("expiresIn") == null
                ? 120 : json.getLong("expiresIn");
            return new Token(token == null ? "" : token.strip(), expires);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.warn("BFF gateway-token unavailable for account {}: {}", accountId, e.getMessage());
            return new Token("", 0);
        }
    }

    private static String normalize(String value) {
        if (value == null) return "";
        String s = value.strip();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }
}
