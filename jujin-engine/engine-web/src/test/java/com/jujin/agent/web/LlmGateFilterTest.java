package com.jujin.agent.web;

import com.jujin.agent.assess.llm.LlmCredentialSource;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class LlmGateFilterTest {

    @BeforeEach
    void installGate() {
        LlmGate.install(List.of("/api/chat"), List.of("/api/chat", "/healthz"));
    }

    private static HttpExchange ctx(String path, int[] status) {
        return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
            HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
            (p, m, a) -> switch (m.getName()) {
                case "path" -> path;
                case "sendJson" -> { status[0] = (Integer) a[0]; yield null; }
                case "toString" -> "Ctx";
                case "hashCode" -> System.identityHashCode(p);
                case "equals" -> p == a[0];
                default -> null;
            });
    }

    @Test
    void skipsNonLlmPathsAndAllowsWhenKeyExists() throws Exception {
        var nextCalled = new AtomicBoolean();
        RouteHandler next = c -> nextCalled.set(true);

        new LlmGateFilter(account -> null).doFilter(ctx("/healthz", new int[1]), next);
        assertTrue(nextCalled.get(), "非 LLM 路径必须放行");

        nextCalled.set(false);
        RequestContext.call(RequestAccount.local("local"), () -> {
            new LlmGateFilter(account -> "sk-123").doFilter(ctx("/api/chat", new int[1]), next);
            return null;
        });
        assertTrue(nextCalled.get(), "账户有 key 时必须放行");
    }

    @Test
    void blocksLlmPathWithoutCredential() throws Exception {
        var nextCalled = new AtomicBoolean();
        var status = new int[1];
        new LlmGateFilter(account -> " ").doFilter(ctx("/api/chat", status), c -> nextCalled.set(true));
        assertFalse(nextCalled.get());
        assertEquals(503, status[0]);
    }
}
