package com.jujin.agent.cloud;

import com.jujin.agent.cloud.adapter.auth.CloudJwtVerifier;


import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 内部 token 的边界：错 aud/过期/错签名/缺 account 都不能进入业务层。 */
class CloudJwtVerifierTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final long NOW = 1_700_000_000L;

    private static String token(String secret, Map<String, Object> payload) throws Exception {
        String header = base64(JsonUtils.toJson(Map.of("alg", "HS256", "typ", "JWT"))
            .getBytes(StandardCharsets.UTF_8));
        String body = base64(JsonUtils.toJson(payload).getBytes(StandardCharsets.UTF_8));
        String input = header + "." + body;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return input + "." + base64(mac.doFinal(input.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String base64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static Map<String, Object> claims(long exp) {
        return Map.of(
            "iss", "bff",
            "aud", "jujin-agent",
            "sub", "user_123",
            "account_id", "acc_456",
            "request_id", "req_789",
            "scope", "chat diagnose",
            "exp", exp);
    }

    private static CloudJwtVerifier verifier() {
        return new CloudJwtVerifier(SECRET, "jujin-agent", "bff");
    }

    @Test
    void validTokenBindsUserAccountAndScopes() throws Exception {
        RequestAccount account = verifier().verify(token(SECRET, claims(NOW + 60)), NOW);

        assertEquals("user_123", account.userId());
        assertEquals("acc_456", account.accountId());
        assertEquals("req_789", account.requestId());
        assertTrue(account.hasRole("chat"));
        assertTrue(account.hasRole("diagnose"));
    }

    @Test
    void expiredTokenIsRejected() throws Exception {
        var ex = assertThrows(CloudJwtVerifier.InvalidTokenException.class,
            () -> verifier().verify(token(SECRET, claims(NOW - 120)), NOW));
        assertTrue(ex.getMessage().contains("过期"), ex.getMessage());
    }

    @Test
    void wrongAudienceIsRejected() throws Exception {
        var p = new java.util.LinkedHashMap<String, Object>(claims(NOW + 60));
        p.put("aud", "another-service");
        var ex = assertThrows(CloudJwtVerifier.InvalidTokenException.class,
            () -> verifier().verify(token(SECRET, p), NOW));
        assertTrue(ex.getMessage().contains("audience"), ex.getMessage());
    }

    @Test
    void audienceArrayMatchesAnyElement() throws Exception {
        var p = new java.util.LinkedHashMap<String, Object>(claims(NOW + 60));
        p.put("aud", java.util.List.of("another-service", "jujin-agent"));
        assertEquals("acc_456", verifier().verify(token(SECRET, p), NOW).accountId());

        var miss = new java.util.LinkedHashMap<String, Object>(claims(NOW + 60));
        miss.put("aud", java.util.List.of("another-service", "third-service"));
        var ex = assertThrows(CloudJwtVerifier.InvalidTokenException.class,
            () -> verifier().verify(token(SECRET, miss), NOW));
        assertTrue(ex.getMessage().contains("audience"), ex.getMessage());
    }

    @Test
    void missingAccountOrUserIsRejected() throws Exception {
        var p = new java.util.LinkedHashMap<String, Object>(claims(NOW + 60));
        p.remove("account_id");
        assertThrows(CloudJwtVerifier.InvalidTokenException.class,
            () -> verifier().verify(token(SECRET, p), NOW));
    }

    @Test
    void badSignatureAndNoneAlgAreRejected() throws Exception {
        String good = token(SECRET, claims(NOW + 60));
        String tampered = good.substring(0, good.length() - 2) + "xx";
        assertThrows(CloudJwtVerifier.InvalidTokenException.class,
            () -> verifier().verify(tampered, NOW));

        String header = base64("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
        String body = base64(JsonUtils.toJson(claims(NOW + 60)).getBytes(StandardCharsets.UTF_8));
        assertThrows(CloudJwtVerifier.InvalidTokenException.class,
            () -> verifier().verify(header + "." + body + ".", NOW));
    }
}
