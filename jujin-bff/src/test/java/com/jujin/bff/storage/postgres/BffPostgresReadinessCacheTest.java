package com.jujin.bff.storage.postgres;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * `/readyz` 探针结果缓存（1s TTL）。
 *
 * <p>动机：负载均衡可能每秒多次探测，每次新建 PG 短连接会被高频探针打满连接数。
 * 缓存只压制“1 秒内重复探测”，不改变 503 语义：失败/异常也会缓存，过期后重新探测。
 */
class BffPostgresReadinessCacheTest {

    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private final AtomicInteger probes = new AtomicInteger();
    private final AtomicBoolean probeResult = new AtomicBoolean(true);

    private BffPostgresReadiness readiness() {
        return new BffPostgresReadiness(() -> {
            probes.incrementAndGet();
            return probeResult.get();
        }, clock::get, 1000L);
    }

    @Test
    void repeatedCallsWithinTtlProbeOnlyOnce() {
        var readiness = readiness();
        assertTrue(readiness.ready());
        clock.addAndGet(500);
        assertTrue(readiness.ready());
        clock.addAndGet(499);
        assertTrue(readiness.ready());
        assertEquals(1, probes.get(), "TTL 内必须命中缓存");
    }

    @Test
    void expiredTtlProbesAgainAndReflectsNewResult() {
        var readiness = readiness();
        assertTrue(readiness.ready());
        assertEquals(1, probes.get());

        clock.addAndGet(1000);
        probeResult.set(false);
        assertFalse(readiness.ready(), "TTL 过期后必须重新探测并反映新结果");
        assertEquals(2, probes.get());

        clock.addAndGet(1000);
        probeResult.set(true);
        assertTrue(readiness.ready());
        assertEquals(3, probes.get());
    }

    @Test
    void failureIsCachedWithinTtl() {
        probeResult.set(false);
        var readiness = readiness();
        assertFalse(readiness.ready());
        clock.addAndGet(999);
        assertFalse(readiness.ready());
        assertEquals(1, probes.get(), "失败也不能在 TTL 内重复打 DB");
    }

    @Test
    void probeExceptionReturnsFalseAndIsCached() {
        var readiness = new BffPostgresReadiness(() -> {
            probes.incrementAndGet();
            throw new IllegalStateException("probe exploded");
        }, clock::get, 1000L);

        assertFalse(readiness.ready());
        clock.addAndGet(500);
        assertFalse(readiness.ready());
        assertEquals(1, probes.get(), "异常结果同样缓存，避免故障期间反复探测");
    }
}
