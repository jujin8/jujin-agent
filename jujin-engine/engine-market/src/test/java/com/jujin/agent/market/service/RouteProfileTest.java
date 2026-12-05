package com.jujin.agent.market.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RouteProfileTest {

    @Test
    void parsesWireNamesCaseInsensitivelyAndDefaultsToQuality() {
        assertEquals(RouteProfile.QUALITY, RouteProfile.parse(null));
        assertEquals(RouteProfile.QUALITY, RouteProfile.parse(" "));
        assertEquals(RouteProfile.SPEED, RouteProfile.parse("SPEED"));
        assertEquals(RouteProfile.LOCAL_FIRST, RouteProfile.parse("local_first"));
        assertThrows(IllegalArgumentException.class, () -> RouteProfile.parse("fastest"));
        assertTrue(RouteProfile.QUALITY.isMerge());
        assertFalse(RouteProfile.SPEED.isMerge());
        assertEquals(RouteProfile.QUALITY, RouteProfile.orDefault(null));
    }
}
