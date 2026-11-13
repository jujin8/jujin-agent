package com.jujin.agent.web.handler;

import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** SPA fallback 的边界：导航路径才回退，API/资源缺失不能被 HTML 吞掉。 */
class SpaFallbackHandlerTest {

    private static final class FakeCtx {
        String path;
        int status;
        String json;

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(),
                new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "path" -> path;
                    case "sendJson" -> { status = (int) a[0]; json = String.valueOf(a[1]); yield null; }
                    case "setStatus" -> { status = (int) a[0]; yield p; }
                    case "setHeader" -> p;
                    case "body" -> null;
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> defaultValue(m.getReturnType());
                });
        }

        private static Object defaultValue(Class<?> t) {
            if (t == boolean.class) return false;
            if (t == int.class) return 0;
            if (t == long.class) return 0L;
            if (t == Optional.class) return Optional.empty();
            return null;
        }
    }

    @Test
    void apiMissIsStillJson404() throws Exception {
        var ctx = new FakeCtx();
        ctx.path = "/api/no-such-route";
        new SpaFallbackHandler().handle(ctx.proxy());
        assertEquals(404, ctx.status);
        assertNotNull(ctx.json, "API 未知路由必须返回 JSON，而不是 index.html");
    }

    @Test
    void assetMissIsNotSpaShell() throws Exception {
        var ctx = new FakeCtx();
        ctx.path = "/assets/missing.js";
        new SpaFallbackHandler().handle(ctx.proxy());
        assertEquals(404, ctx.status);
    }

    @Test
    void navigationPathIsEligible() {
        assertTrue(SpaFallbackHandler.navigation("/reports"));
        assertTrue(SpaFallbackHandler.navigation("/content-index"));
        assertFalse(SpaFallbackHandler.navigation("/api/reports"));
        assertFalse(SpaFallbackHandler.navigation("/reports.json"));
        assertFalse(SpaFallbackHandler.navigation("/assets/app.js"));
    }
}
