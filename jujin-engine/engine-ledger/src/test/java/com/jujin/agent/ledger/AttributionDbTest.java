package com.jujin.agent.ledger;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AttributionDbTest {

    @Test
    void accountIdMustBeExplicit() {
        assertThrows(IllegalArgumentException.class, () -> AttributionDb.requireAccount(null));
        assertThrows(IllegalArgumentException.class, () -> AttributionDb.requireAccount("  "));
        assertDoesNotThrow(() -> AttributionDb.requireAccount("local"));
    }

    @Test
    void instantsAcceptIsoAndSqliteText() {
        var instant = Instant.parse("2026-12-05T01:02:03Z");
        assertEquals(instant, AttributionDb.asInstant(instant));
        assertEquals(instant, AttributionDb.asInstant("2026-12-05T01:02:03Z"));
        assertEquals(instant, AttributionDb.asInstant("2026-12-05 01:02:03"));
        var expected = LocalDateTime.of(2026, 12, 5, 1, 2, 3)
            .toInstant(ZoneOffset.UTC);
        assertEquals(expected, AttributionDb.asInstant("2026-12-05 01:02:03"));
        assertNull(AttributionDb.asInstant(null));
    }

    @Test
    void datesAcceptLocalDateSqlDateAndTimestampText() {
        var date = LocalDate.of(2026, 12, 5);
        assertEquals(date, AttributionDb.asDate(date));
        assertEquals(date, AttributionDb.asDate(java.sql.Date.valueOf(date)));
        assertEquals(date, AttributionDb.asDate("2026-12-05 01:02:03"));
    }

    @Test
    void scalarNormalizationIsStable() {
        assertEquals("", AttributionDb.str(null));
        assertEquals("x", AttributionDb.str("x"));
        assertEquals("", AttributionDb.nullToEmpty(null));
        assertEquals("abc", AttributionDb.truncate("abcdef", 3));
        assertNull(AttributionDb.truncate(null, 3));
        assertEquals(2.5, AttributionDb.dbl(2.5));
        assertNull(AttributionDb.dbl(null));
        assertEquals("UNKNOWN", AttributionDb.qualityOf(null));
        assertEquals("OK", AttributionDb.defaultQuality("backtest"));
        assertEquals("UNKNOWN", AttributionDb.defaultQuality("diagnosis"));
        assertEquals(7, AttributionDb.defaultCoverage("backtest"));
        assertNull(AttributionDb.defaultCoverage("diagnosis"));
    }

    @Test
    void confidenceAcceptsBothPercentAndFraction() {
        assertEquals(0.73, AttributionDb.normalizeConfidence(73.0));
        assertEquals(0.73, AttributionDb.normalizeConfidence(0.73));
        assertNull(AttributionDb.normalizeConfidence(null));
    }

    @Test
    void invalidationKindsAreDedupedLowercasedAndBadInputIsEmpty() {
        assertEquals(List.of("price_below", "event"),
            AttributionDb.parseInvalidationKinds("""
                [{"kind":"Price_Below"},{"kind":"event"},{"kind":" price_below "}]
                """));
        assertTrue(AttributionDb.parseInvalidationKinds("not json").isEmpty());
        assertTrue(AttributionDb.parseInvalidationKinds("[]").isEmpty());
    }

    @Test
    void bucketExpressionsCoverEverySliceAndDefault() {
        assertTrue(AttributionDb.bucketExpr("pos").contains("ctx_pos_pct"));
        assertTrue(AttributionDb.bucketExpr("trend").contains("ctx_trend20"));
        assertTrue(AttributionDb.bucketExpr("vol").contains("ctx_vol20"));
        assertTrue(AttributionDb.bucketExpr("mkt").contains("ctx_mkt_trend20"));
        assertEquals("''", AttributionDb.bucketExpr("unknown"));
        assertEquals("''", AttributionDb.bucketExpr(null));
    }
}
