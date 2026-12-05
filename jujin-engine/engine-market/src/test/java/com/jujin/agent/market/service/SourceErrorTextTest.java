package com.jujin.agent.market.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SourceErrorTextTest {

    @Test
    void redactsBearerJsonUrlAndQuerySecrets() {
        var raw = "Authorization: Bearer abc123\n"
            + "{\"apiKey\":\"k-123\",\"token\":\"t-456\"} "
            + "https://user:pass@example.com/x?token=secret&sig=xyz";
        var brief = SourceErrorText.brief(raw);
        assertFalse(brief.contains("abc123"));
        assertFalse(brief.contains("k-123"));
        assertFalse(brief.contains("t-456"));
        assertFalse(brief.contains("secret"));
        assertFalse(brief.contains("xyz"));
        assertTrue(brief.contains("***"));
        assertFalse(brief.contains("\n"));
    }

    @Test
    void emptiesAndTruncates() {
        assertEquals("-", SourceErrorText.brief(null));
        assertEquals("-", SourceErrorText.brief("  "));
        var longText = "x".repeat(300);
        assertEquals(160, SourceErrorText.brief(longText).length());
        assertTrue(SourceErrorText.brief(longText).endsWith("..."));
    }
}
