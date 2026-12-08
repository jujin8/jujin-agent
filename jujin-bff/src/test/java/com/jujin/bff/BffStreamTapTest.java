package com.jujin.bff;

import com.jujin.bff.billing.BffStreamTap;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BffStreamTapTest {

    @Test
    void findsTurnEndAcrossChunks() {
        var tap = new BffStreamTap();
        tap.accept("event: text\ndata: {\"type\":\"model_delta\"}\n\n");
        assertNull(tap.turnEnd());
        tap.accept("event: turn_end\ndata: {\"type\":\"turn_end\",\"sessionId\":\"s1\",");
        tap.accept("\"turnId\":\"t1\"}\n\n");
        assertNotNull(tap.turnEnd());
        assertEquals("s1", tap.turnEnd().sessionId());
        assertEquals("t1", tap.turnEnd().turnId());
    }

    @Test
    void ignoresStreamsWithoutTurnEnd() {
        var tap = new BffStreamTap();
        tap.accept("data: {\"type\":\"turn_start\",\"turnId\":\"t1\",\"sessionId\":\"s1\"}\n\n");
        assertNull(tap.turnEnd());
    }
}
