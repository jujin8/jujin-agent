package com.jujin.agent.market.source;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SourceRouteProfileTest {

    @Test
    void parsesWireNamesCaseInsensitivelyAndDefaultsToQuality() {
        assertEquals(SourceRouteProfile.QUALITY, SourceRouteProfile.parse(null));
        assertEquals(SourceRouteProfile.QUALITY, SourceRouteProfile.parse(" "));
        assertEquals(SourceRouteProfile.SPEED, SourceRouteProfile.parse("SPEED"));
        assertEquals(SourceRouteProfile.LOCAL_FIRST, SourceRouteProfile.parse("local_first"));
        assertThrows(IllegalArgumentException.class, () -> SourceRouteProfile.parse("fastest"));
        assertTrue(SourceRouteProfile.QUALITY.isMerge());
        assertFalse(SourceRouteProfile.SPEED.isMerge());
        assertEquals(SourceRouteProfile.QUALITY, SourceRouteProfile.orDefault(null));
    }
}
