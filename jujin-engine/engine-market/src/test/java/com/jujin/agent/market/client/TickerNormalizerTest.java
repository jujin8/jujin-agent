package com.jujin.agent.market.client;

import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TickerNormalizerTest {

    @Test
    void normalizesCnForms() {
        assertEquals("600519", TickerNormalizer.normalize("sh600519"));
        assertEquals("600519", TickerNormalizer.normalize("600519.SH"));
        assertEquals("000001", TickerNormalizer.normalize("000001"));
        assertEquals("", TickerNormalizer.normalize("60051"));
        assertEquals("", TickerNormalizer.normalize(null));
    }

    @Test
    void normalizesUsAndHk() {
        assertEquals("AAPL", TickerNormalizer.normalize("aapl"));
        assertEquals("BRK", TickerNormalizer.normalize("BRK.B"));
        assertEquals("00700", TickerNormalizer.normalize("0700.HK"));
        assertEquals("00700", TickerNormalizer.normalize("HK00700"));
        assertEquals("00700", TickerNormalizer.normalize("700", Market.HK));
    }

    @Test
    void buildsExternalSymbolsWithBeijingPrefix() {
        assertEquals("sh600519", TickerNormalizer.qualified("600519"));
        assertEquals("bj920001", TickerNormalizer.qualified("920001"));
        assertEquals("bj430047", TickerNormalizer.qualified("430047"));
        assertEquals("sz000001", TickerNormalizer.qualified("000001"));
        assertEquals("600519.SH", TickerNormalizer.toTickFlow("600519", Market.CN));
        assertEquals("AAPL.US", TickerNormalizer.toTickFlow("AAPL", Market.US));
        assertEquals("700.HK", TickerNormalizer.toYahoo("00700", Market.HK));
    }

    @Test
    void detectsMarketsAndNormalizesPrefixForms() {
        assertEquals("688017", TickerNormalizer.normalize("688017"));
        assertEquals("600519", TickerNormalizer.normalize("SH600519"));
        assertEquals("600519", TickerNormalizer.normalize("600519.sh"));
        assertEquals("000858", TickerNormalizer.normalize("SZ000858"));
        assertEquals("sh", TickerNormalizer.marketPrefix("600519"));
        assertEquals("sz", TickerNormalizer.marketPrefix("000858"));
        assertEquals("bj", TickerNormalizer.marketPrefix("832000"));
        assertEquals("sh600519", TickerNormalizer.qualified("600519"));
        assertEquals("bj832000", TickerNormalizer.qualified("832000"));
        assertEquals("AAPL", TickerNormalizer.toYahoo("AAPL", Market.US));
        assertEquals(Market.CN, Market.detect("600519"));
        assertEquals(Market.US, Market.detect("AAPL"));
        assertEquals(Market.HK, Market.detect("00700"));
        assertEquals(Market.HK, Market.detect("0700.HK"));
        assertEquals("", TickerNormalizer.normalize(""));
        assertEquals("", TickerNormalizer.normalize("12345"));
    }
}
