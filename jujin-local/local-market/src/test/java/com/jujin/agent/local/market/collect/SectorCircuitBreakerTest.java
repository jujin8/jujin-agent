package com.jujin.agent.local.market.collect;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class SectorCircuitBreakerTest {

    @Test
    void opensForCooldownThenAllowsProbe() {
        var now = new AtomicLong(1_000_000_000L);
        var breaker = new SectorCircuitBreaker(Duration.ofMinutes(5), now::get);

        assertFalse(breaker.isOpen());
        breaker.recordFailure("empty reply");
        assertTrue(breaker.isOpen());
        assertEquals("empty reply", breaker.lastFailure());

        now.addAndGet(Duration.ofMinutes(5).toNanos());
        assertFalse(breaker.isOpen(), "冷却结束应允许重新探测");
    }

    @Test
    void successClearsFailureState() {
        var breaker = new SectorCircuitBreaker(Duration.ofMinutes(5), () -> 0L);
        breaker.recordFailure("reset");
        assertTrue(breaker.isOpen());

        breaker.recordSuccess();
        assertFalse(breaker.isOpen());
        assertNull(breaker.lastFailure());
    }
}
