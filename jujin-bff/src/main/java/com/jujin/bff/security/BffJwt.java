package com.jujin.bff.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BFF 的最小 HS256 JWT 实现：
 * <ul>
 *   <li>验证外部用户 token（BFF 自己的用户体系签发）；</li>
 *   <li>为每次调用 Cloud 重新签发短时内部 token，Agent 只认内部 token。</li>
 * </ul>
 *
 * <p>外部 token 的 {@code X-BFF-Subject} 不再被信任；account/user 只从签名后的
 * claims 读取。算法固定 HS256，拒绝 {@code alg=none} 和任何非对称算法。
 */
public final class BffJwt {

    private static final Pattern STRING_CLAIM = Pattern.compile(
        "\"%s\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Pattern NUMBER_CLAIM = Pattern.compile(
        "\"%s\"\\s*:\\s*(-?\\d+)");

    public record Claims(String userId, String accountId, String requestId, Set<String> scopes) {}

    private BffJwt() {}

    public static String mint(String secret, String issuer, String audience,
                       String userId, String accountId, String requestId,
                       Instant now, long ttlSeconds) {
        if (secret == null || secret.length() < 32) {
            throw new IllegalArgumentException("BFF JWT secret 至少 32 字符");
        }
        String header = base64Url("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        String payload = base64Url("{"
            + "\"iss\":\"" + escape(issuer) + "\","
            + "\"aud\":\"" + escape(audience) + "\","
            + "\"sub\":\"" + escape(userId) + "\","
            + "\"account_id\":\"" + escape(accountId) + "\","
            + "\"request_id\":\"" + escape(requestId) + "\","
            + "\"iat\":" + now.getEpochSecond() + ","
            + "\"exp\":" + (now.getEpochSecond() + Math.max(1, ttlSeconds))
            + "}");
        String signingInput = header + "." + payload;
        return signingInput + "." + base64Url(hmac(secret, signingInput));
    }

    public static Claims verify(String token, String secret, String issuer, String audience) {
        if (token == null || token.isBlank()) throw new InvalidToken("缺少外部 Bearer token");
        if (secret == null || secret.length() < 32) {
            throw new IllegalStateException("BFF external JWT secret 未配置或不足 32 字符");
        }
        String[] parts = token.strip().split("\\.");
        if (parts.length != 3) throw new InvalidToken("JWT 格式错误");
        String header = decodeText(parts[0]);
        if (!header.matches("(?s).*\"alg\"\\s*:\\s*\"HS256\".*")) {
            throw new InvalidToken("只接受 HS256");
        }
        byte[] expected = hmac(secret, parts[0] + "." + parts[1]);
        byte[] actual = decode(parts[2]);
        if (!MessageDigest.isEqual(expected, actual)) throw new InvalidToken("签名不匹配");

        String payload = decodeText(parts[1]);
        long now = Instant.now().getEpochSecond();
        long exp = number(payload, "exp");
        if (now > exp + 30) throw new InvalidToken("token 已过期");
        String aud = string(payload, "aud");
        if (!audience.equals(aud)) throw new InvalidToken("audience 不匹配");
        if (issuer != null && !issuer.isBlank()) {
            String iss = string(payload, "iss");
            if (!issuer.equals(iss)) throw new InvalidToken("issuer 不匹配");
        }
        String userId = string(payload, "sub");
        String accountId = string(payload, "account_id");
        if (userId.isBlank() || accountId.isBlank()) {
            throw new InvalidToken("token 缺少 sub/account_id");
        }
        return new Claims(userId, accountId, string(payload, "request_id"), scopes(payload));
    }

    private static Set<String> scopes(String payload) {
        String raw = string(payload, "scope");
        var out = new LinkedHashSet<String>();
        if (!raw.isBlank()) {
            for (String s : raw.strip().split("\\s+")) if (!s.isBlank()) out.add(s);
        }
        return Set.copyOf(out);
    }

    private static String string(String json, String key) {
        Matcher m = Pattern.compile(STRING_CLAIM.pattern().formatted(Pattern.quote(key)))
            .matcher(json);
        return m.find() ? unescape(m.group(1)) : "";
    }

    private static long number(String json, String key) {
        Matcher m = Pattern.compile(NUMBER_CLAIM.pattern().formatted(Pattern.quote(key)))
            .matcher(json);
        if (!m.find()) throw new InvalidToken("JWT 缺少 " + key);
        try {
            return Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            throw new InvalidToken("JWT " + key + " 不是数字");
        }
    }

    private static byte[] hmac(String secret, String input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(input.getBytes(StandardCharsets.US_ASCII));
        } catch (Exception e) {
            throw new IllegalStateException("无法计算 JWT 签名", e);
        }
    }

    private static String base64Url(String s) {
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String decodeText(String part) {
        try {
            return new String(decode(part), StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            throw new InvalidToken("JWT Base64URL 非法");
        }
    }

    private static byte[] decode(String part) {
        try {
            return Base64.getUrlDecoder().decode(part);
        } catch (IllegalArgumentException e) {
            throw new InvalidToken("JWT Base64URL 非法");
        }
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String unescape(String s) {
        return s.replace("\\\"", "\"").replace("\\\\", "\\");
    }

    public static final class InvalidToken extends RuntimeException {
        public InvalidToken(String message) { super(message); }
    }
}
