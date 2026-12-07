package com.jujin.agent.cloud;

import com.jujin.agent.cloud.adapter.auth.CloudAuthFilter;
import com.jujin.agent.cloud.adapter.auth.CloudJwtVerifier;


import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** cloud 请求不能在没有内部 token 时进入业务；成功时账户只来自 token。 */
class CloudAuthFilterTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    private static final class FakeCtx {
        final Map<String, String> headers = new HashMap<>();
        Integer status;
        String json;

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(),
                new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "header" -> Optional.ofNullable(headers.get((String) a[0]));
                    case "sendJson" -> {
                        status = ((Number) a[0]).intValue();
                        json = JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }

    private static String token(String accountId, String userId, long exp) throws Exception {
        String header = b64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        String payload = b64(JsonUtils.toJson(Map.of(
            "aud", "jujin-agent", "sub", userId, "account_id", accountId,
            "exp", exp, "request_id", "req-token")));
        String input = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return input + "." + b64(mac.doFinal(input.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String b64(String s) {
        return b64(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static CloudAuthFilter filter() {
        return new CloudAuthFilter(new CloudJwtVerifier(SECRET, "jujin-agent", ""));
    }

    @Test
    void validTokenBindsRequestContext() throws Exception {
        var ctx = new FakeCtx();
        ctx.headers.put("Authorization", "Bearer " + token("acc_1", "user_1",
            System.currentTimeMillis() / 1000 + 60));
        var seen = new AtomicReference<String>();
        RouteHandler next = c -> seen.set(RequestContext.require().accountId());

        filter().doFilter(ctx.proxy(), next);

        assertEquals("acc_1", seen.get());
        assertNull(ctx.status, "成功不应写错误响应");
        assertTrue(RequestContext.current().isEmpty(), "作用域必须在请求结束后退出");
    }

    @Test
    void missingOrMalformedTokenIs401() throws Exception {
        var noHeader = new FakeCtx();
        filter().doFilter(noHeader.proxy(), c -> {});
        assertEquals(401, noHeader.status);
        assertTrue(noHeader.json.contains("UNAUTHORIZED"), noHeader.json);

        var bad = new FakeCtx();
        bad.headers.put("Authorization", "Bearer not-a-jwt");
        filter().doFilter(bad.proxy(), c -> fail("非法 token 不应进入 handler"));
        assertEquals(401, bad.status);
    }

    @Test
    void requestIdHeaderOverridesTokenClaim() throws Exception {
        var ctx = new FakeCtx();
        ctx.headers.put("Authorization", "Bearer " + token("acc_1", "user_1",
            System.currentTimeMillis() / 1000 + 60));
        ctx.headers.put("X-Request-Id", "req-header");
        var seen = new AtomicReference<String>();
        filter().doFilter(ctx.proxy(), c -> seen.set(RequestContext.require().requestId()));

        assertEquals("req-header", seen.get());
    }
}
