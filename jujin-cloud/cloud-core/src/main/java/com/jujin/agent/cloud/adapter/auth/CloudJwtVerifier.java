package com.jujin.agent.cloud.adapter.auth;


import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 内部租户 JWT 校验（HS256）—— BFF → agent 的唯一身份来源。
 *
 * <p>只接受 {@code aud=jujin-agent}、未过期、带 {@code account_id} 的 token；
 * 不读 body/header 里的 accountId，也不回落到 local。签名算法固定 HS256，
 * 拒绝 {@code alg=none} 与任何非对称算法（当前内部密钥模型就是共享密钥）。
 *
 * <p>这是**最小实现**：只覆盖内部短时 token 需要的字段（iss/aud/sub/account_id/
 * request_id/scope）。以后接 JWKS/RS256 时换实现，不改 filter 的调用面。
 */
public final class CloudJwtVerifier {

    private final byte[] secret;
    private final String audience;
    private final String issuer;
    private final long clockSkewSeconds;

    public CloudJwtVerifier(String secret, String audience, String issuer) {
        this(secret, audience, issuer, 30);
    }

    public CloudJwtVerifier(String secret, String audience, String issuer, long clockSkewSeconds) {
        if (secret == null || secret.length() < 32) {
            throw new IllegalArgumentException("cloud 内部 JWT secret 至少 32 字符");
        }
        if (audience == null || audience.isBlank()) {
            throw new IllegalArgumentException("cloud 内部 JWT audience 不得为空");
        }
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.audience = audience;
        this.issuer = issuer == null ? "" : issuer.strip();
        this.clockSkewSeconds = Math.max(0, clockSkewSeconds);
    }

    public RequestAccount verify(String token) {
        return verify(token, Instant.now().getEpochSecond());
    }

    /** 测试用：指定当前时间，避免依赖系统时钟。 */
    public RequestAccount verify(String token, long nowEpochSeconds) {
        if (token == null || token.isBlank()) throw new InvalidTokenException("缺少内部 token");
        String[] parts = token.strip().split("\\.");
        if (parts.length != 3) throw new InvalidTokenException("JWT 格式错误");

        JsonObject header = parse(parts[0], "header");
        String alg = header.getString("alg");
        if (!"HS256".equals(alg)) throw new InvalidTokenException("只接受 HS256");

        byte[] expected = hmac(parts[0] + "." + parts[1]);
        byte[] actual = decode(parts[2]);
        if (!MessageDigest.isEqual(expected, actual)) {
            throw new InvalidTokenException("签名不匹配");
        }

        JsonObject payload = parse(parts[1], "payload");
        long exp = number(payload, "exp", "缺少 exp");
        if (nowEpochSeconds > exp + clockSkewSeconds) {
            throw new InvalidTokenException("token 已过期");
        }
        Long nbf = optionalNumber(payload, "nbf");
        if (nbf != null && nowEpochSeconds + clockSkewSeconds < nbf) {
            throw new InvalidTokenException("token 尚未生效");
        }
        if (!audienceMatches(payload)) {
            throw new InvalidTokenException("audience 不匹配");
        }
        if (!issuer.isEmpty()) {
            String iss = payload.getString("iss");
            if (!issuer.equals(iss)) throw new InvalidTokenException("issuer 不匹配");
        }

        String accountId = text(payload, "account_id");
        if (accountId.isBlank()) throw new InvalidTokenException("缺少 account_id");
        String userId = text(payload, "sub");
        if (userId.isBlank()) throw new InvalidTokenException("缺少 sub");
        String requestId = text(payload, "request_id");
        return new RequestAccount(userId, accountId, requestId.isBlank() ? null : requestId,
            scopes(payload));
    }

    private byte[] hmac(String signingInput) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII));
        } catch (Exception e) {
            throw new IllegalStateException("无法计算 JWT 签名", e);
        }
    }

    private static JsonObject parse(String part, String what) {
        try {
            return JsonUtils.parseObject(new String(decode(part), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new InvalidTokenException("JWT " + what + " 无法解析");
        }
    }

    private static byte[] decode(String part) {
        try {
            return Base64.getUrlDecoder().decode(part);
        } catch (IllegalArgumentException e) {
            throw new InvalidTokenException("JWT Base64URL 非法");
        }
    }

    private static long number(JsonObject object, String key, String message) {
        Long value = optionalNumber(object, key);
        if (value == null) throw new InvalidTokenException(message);
        return value;
    }

    private static Long optionalNumber(JsonObject object, String key) {
        try {
            return object.getLong(key);
        } catch (RuntimeException e) {
            throw new InvalidTokenException("JWT " + key + " 不是数字");
        }
    }

    private static String text(JsonObject object, String key) {
        String value = object.getString(key);
        return value == null ? "" : value.strip();
    }

    /**
     * JWT 的 {@code aud} 可以是字符串或数组（RFC 7519）；数组中**任一**匹配即通过。
     * 旧实现只取第一个元素，会让合法 token 在多 audience 场景下被误拒。
     */
    private boolean audienceMatches(JsonObject payload) {
        Object raw = payload.get("aud");
        if (raw instanceof String direct) return audience.equals(direct.strip());
        if (raw instanceof JsonArray arr) {
            for (int i = 0; i < arr.size(); i++) {
                String value = arr.getString(i);
                if (value != null && audience.equals(value.strip())) return true;
            }
        }
        return false;
    }

    private static Set<String> scopes(JsonObject payload) {
        var out = new LinkedHashSet<String>();
        Object raw = payload.get("scope");
        if (raw instanceof String scope && !scope.isBlank()) {
            for (String s : scope.strip().split("\\s+")) out.add(s);
        } else if (raw instanceof JsonArray arr) {
            for (int i = 0; i < arr.size(); i++) {
                String s = arr.getString(i);
                if (s != null && !s.isBlank()) out.add(s);
            }
        }
        return Set.copyOf(out);
    }

    /** 校验失败 —— filter 统一映射为 401，不向客户端泄漏签名/密钥细节。 */
    public static final class InvalidTokenException extends RuntimeException {
        public InvalidTokenException(String message) {
            super(message);
        }
    }
}
