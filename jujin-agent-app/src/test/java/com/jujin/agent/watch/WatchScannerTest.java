package com.jujin.agent.watch;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class WatchScannerTest {

    private static WatchScanner scanner(Clock clock) {
        return new WatchScanner(null, null, null, null, null, null, null, null, null,
            clock, 1.0, 1);
    }

    @Test
    void tradingHoursAreWeekdayShanghaiTimes() {
        var thursday = Clock.fixed(Instant.parse("2026-11-12T02:00:00Z"), ZoneOffset.UTC); // 10:00
        var saturday = Clock.fixed(Instant.parse("2026-11-14T02:00:00Z"), ZoneOffset.UTC);
        var lunch = Clock.fixed(Instant.parse("2026-11-12T04:30:00Z"), ZoneOffset.UTC); // 12:30
        var close = Clock.fixed(Instant.parse("2026-11-12T07:10:00Z"), ZoneOffset.UTC); // 15:10

        assertTrue(scanner(thursday).tradingHours());
        assertFalse(scanner(saturday).tradingHours());
        assertFalse(scanner(lunch).tradingHours());
        assertFalse(scanner(close).tradingHours());
    }
}
