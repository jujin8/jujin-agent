package com.jujin.agent.assess.llm;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LlmHealthProbeInvalidateTest {

    private final AtomicInteger calls = new AtomicInteger();

    private LlmClient client(LlmHealth.Status status) {
        return (LlmClient) Proxy.newProxyInstance(
            LlmClient.class.getClassLoader(), new Class<?>[]{LlmClient.class},
            (p, m, a) -> switch (m.getName()) {
                case "health" -> {
                    calls.incrementAndGet();
                    yield new LlmHealth(status, status == LlmHealth.Status.READY ? 200 : 401, 1,
                        status.name());
                }
                case "modelId" -> "m";
                case "providerId" -> "https://gw.example/v1";
                case "toString" -> "FakeLlm";
                case "hashCode" -> System.identityHashCode(p);
                case "equals" -> p == a[0];
                default -> null;
            });
    }

    @Test
    void peekIsCacheOnlyAndInvalidateBustsTheSlot() {
        var probe = new LlmHealthProbe(client(LlmHealth.Status.READY));
        assertNull(probe.peek("alpha"), "未探测时 peek 不能偷偷联网");

        probe.check("alpha");
        assertEquals(1, calls.get());
        assertEquals(LlmHealth.Status.READY, probe.peek("alpha").status());
        assertEquals(1, calls.get(), "peek 命中缓存不能再次联网");

        probe.invalidate("alpha");
        assertNull(probe.peek("alpha"));
        probe.check("alpha");
        assertEquals(2, calls.get(), "invalidate 后必须重新探测");
    }

    @Test
    void inFlightProbeCannotWriteBackAfterInvalidation() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        LlmClient slow = (LlmClient) Proxy.newProxyInstance(
            LlmClient.class.getClassLoader(), new Class<?>[]{LlmClient.class},
            (p, m, a) -> switch (m.getName()) {
                case "health" -> {
                    calls.incrementAndGet();
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    yield new LlmHealth(LlmHealth.Status.READY, 200, 1, "ok");
                }
                case "modelId" -> "m";
                case "providerId" -> "https://gw.example/v1";
                case "toString" -> "SlowLlm";
                case "hashCode" -> System.identityHashCode(p);
                case "equals" -> p == a[0];
                default -> null;
            });
        var probe = new LlmHealthProbe(slow);

        Thread t = Thread.ofVirtual().start(() -> probe.check("alpha"));
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        probe.invalidate("alpha");
        release.countDown();
        t.join(2_000);
        assertNull(probe.peek("alpha"), "在途旧结果不能在 invalidate 后写回");
    }
}
