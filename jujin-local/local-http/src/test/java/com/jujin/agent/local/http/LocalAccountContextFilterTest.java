package com.jujin.agent.local.http;

import com.jujin.agent.local.http.LocalAccountContextFilter;

import com.jujin.agent.local.storage.account.AccountStore;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class LocalAccountContextFilterTest {

    @Test
    void defaultsToCurrentLocalAccount(@TempDir Path home) throws Exception {
        var accounts = new AccountStore(home);
        var filter = new LocalAccountContextFilter(accounts);
        var seen = new AtomicReference<String>();
        var status = new AtomicInteger(200);

        filter.doFilter(ctx(Map.of(), status), c -> seen.set(RequestContext.require().accountId()));

        assertEquals("local", seen.get());
        assertEquals(200, status.get());
        assertTrue(RequestContext.current().isEmpty(), "过滤结束后上下文必须清理");
    }

    @Test
    void explicitLocalAccountHeaderBindsThatAccount(@TempDir Path home) throws Exception {
        var accounts = new AccountStore(home);
        accounts.create("family", "家人账户", Market.CN);
        var filter = new LocalAccountContextFilter(accounts);
        var seen = new AtomicReference<String>();

        filter.doFilter(ctx(Map.of(LocalAccountContextFilter.ACCOUNT_HEADER, "family"), new AtomicInteger(200)),
            c -> seen.set(RequestContext.require().accountId()));

        assertEquals("family", seen.get());
    }

    @Test
    void unknownAccountIsRejectedWithoutFallback(@TempDir Path home) throws Exception {
        var accounts = new AccountStore(home);
        var filter = new LocalAccountContextFilter(accounts);
        var status = new AtomicInteger(200);
        var called = new AtomicInteger();

        filter.doFilter(ctx(Map.of(LocalAccountContextFilter.ACCOUNT_HEADER, "nope"), status),
            c -> called.incrementAndGet());

        assertEquals(0, called.get());
        assertEquals(400, status.get());
    }

    private static HttpExchange ctx(Map<String, String> headers, AtomicInteger status) {
        return (HttpExchange) Proxy.newProxyInstance(
            HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "header" -> Optional.ofNullable(headers.get(String.valueOf(args[0])));
                case "sendJson" -> {
                    status.set((Integer) args[0]);
                    yield null;
                }
                case "toString" -> "ctx";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            });
    }
}
