package com.jujin.bff.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/** 支付回调 HMAC-SHA256 签名。 */
public final class BffSignature {
    private BffSignature() {}

    public static String sign(String secret, String body) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("无法计算回调签名", e);
        }
    }

    public static boolean verify(String secret, String body, String provided) {
        if (secret == null || secret.length() < 32 || provided == null) return false;
        return constantTimeEquals(sign(secret, body), provided);
    }

    /** 支付回调签名覆盖 timestamp + body，timestamp 由调用方做时间窗校验。 */
    public static String sign(String secret, String timestamp, String body) {
        return sign(secret, timestamp + "\n" + body);
    }

    public static boolean verify(String secret, String timestamp, String body, String provided,
                          long nowEpochSeconds, long toleranceSeconds) {
        if (timestamp == null || timestamp.isBlank()) return false;
        long ts;
        try {
            ts = Long.parseLong(timestamp.strip());
        } catch (NumberFormatException e) {
            return false;
        }
        if (Math.abs(nowEpochSeconds - ts) > Math.max(0, toleranceSeconds)) return false;
        if (secret == null || secret.length() < 32) return false;
        return constantTimeEquals(sign(secret, timestamp, body), provided);
    }

    public static boolean constantTimeEquals(String expected, String provided) {
        if (expected == null || provided == null) return false;
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
            provided.strip().toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
    }
}
