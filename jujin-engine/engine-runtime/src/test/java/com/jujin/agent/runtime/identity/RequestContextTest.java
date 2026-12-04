package com.jujin.agent.runtime.identity;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class RequestContextTest {

    @Test
    void requireFailsClosedWithoutScope() {
        assertTrue(RequestContext.current().isEmpty());
        var e = assertThrows(IllegalStateException.class, RequestContext::require);
        assertTrue(e.getMessage().contains("缺少请求级账户上下文"), e.getMessage());
    }

    @Test
    void callBindsAndRestoresNestedScope() throws Exception {
        var outer = new RequestAccount("u1", "a1", "r1", Set.of("user"));
        var inner = new RequestAccount("u2", "a2", "r2", Set.of("admin"));

        RequestContext.call(outer, () -> {
            assertEquals(outer, RequestContext.require());
            RequestContext.run(inner, () -> assertEquals(inner, RequestContext.require()));
            assertEquals(outer, RequestContext.require(), "内层结束后应恢复外层");
            return null;
        });
        assertTrue(RequestContext.current().isEmpty(), "作用域结束后必须清理");
    }

    @Test
    void concurrentScopesDoNotLeak() throws Exception {
        var a = new RequestAccount("u-a", "a", "r-a", Set.of());
        var b = new RequestAccount("u-b", "b", "r-b", Set.of());
        var start = new CountDownLatch(1);

        try (var pool = Executors.newFixedThreadPool(2)) {
            var fa = pool.submit(() -> RequestContext.call(a, () -> {
                start.await();
                return RequestContext.require().accountId();
            }));
            var fb = pool.submit(() -> RequestContext.call(b, () -> {
                start.await();
                return RequestContext.require().accountId();
            }));
            start.countDown();
            assertEquals("a", fa.get(2, TimeUnit.SECONDS));
            assertEquals("b", fb.get(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void requestAccountDefaultsAndLocalIdentity() {
        var local = RequestAccount.local("local");
        assertEquals("local", local.userId());
        assertTrue(local.isLocal());
        assertFalse(local.requestId() == null || local.requestId().isBlank(), "requestId 应自动生成");
        assertTrue(local.roles().isEmpty());

        var cloud = new RequestAccount("u1", "acc-1", null, null);
        assertFalse(cloud.isLocal());
        assertFalse(cloud.requestId() == null || cloud.requestId().isBlank());
        assertThrows(IllegalArgumentException.class,
            () -> new RequestAccount("u1", " ", null, null));
    }
}
