package com.jujin.bff.http;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BffCallbackGuardTest {

    @Test
    void timestampMustBeInsideReplayWindow() {
        long now = 1_700_000_000L;
        assertTrue(BffCallbackGuard.fresh(Long.toString(now), now, 300));
        assertTrue(BffCallbackGuard.fresh(Long.toString(now - 300), now, 300));
        assertFalse(BffCallbackGuard.fresh(Long.toString(now - 301), now, 300));
        assertFalse(BffCallbackGuard.fresh("not-a-number", now, 300));
        assertFalse(BffCallbackGuard.fresh(null, now, 300));
    }
}
