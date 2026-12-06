package com.jujin.agent.storage;

import com.jujin.agent.config.DurationParser;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/** 连接池时长解析：紧凑格式、ISO-8601、null 与非法值的统一口径。 */
class DurationParserTest {

    private static final String KEY = "freeway.db.pool.connection-timeout";

    @Test
    void parsesCompactAndIsoForms() {
        assertEquals(Duration.ofSeconds(30), DurationParser.parse("30s", KEY));
        assertEquals(Duration.ofSeconds(30), DurationParser.parse("30", KEY));
        assertEquals(Duration.ofMinutes(2), DurationParser.parse("2m", KEY));
        assertEquals(Duration.ofHours(1), DurationParser.parse("1h", KEY));
        assertEquals(Duration.ofDays(1), DurationParser.parse("1d", KEY));
        assertEquals(Duration.ofSeconds(30), DurationParser.parse(" PT30S ", KEY));
    }

    @Test
    void nullOrBlankFallsBackToThirtySeconds() {
        assertEquals(Duration.ofSeconds(30), DurationParser.parse(null, KEY));
        assertEquals(Duration.ofSeconds(30), DurationParser.parse("   ", KEY));
    }

    @Test
    void invalidValueFailsWithTheKeyInTheMessage() {
        var e = assertThrows(IllegalArgumentException.class,
            () -> DurationParser.parse("soon", KEY));
        assertTrue(e.getMessage().contains(KEY), e.getMessage());
    }
}
