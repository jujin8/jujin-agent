package com.jujin.agent.market.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class InstrumentIdTest {

    @Test
    void canonicalRoundTripsForAllSupportedAssets() {
        var equity = new InstrumentId(AssetClass.EQUITY, Venue.SSE, "600519", null);
        assertEquals("v1:EQUITY:SSE:600519", equity.canonical());
        assertEquals(equity, InstrumentId.parse(equity.canonical()));

        var future = new InstrumentId(AssetClass.FUTURE, Venue.SHFE, "au", "202612");
        assertEquals("v1:FUTURE:SHFE:AU:202612", future.canonical());
        assertEquals(future, InstrumentId.parse(future.canonical()));

        var continuous = new InstrumentId(AssetClass.FUTURE, Venue.SHFE, "AU", "CONT");
        assertEquals("v1:FUTURE:SHFE:AU:CONT", continuous.canonical());

        var fx = new InstrumentId(AssetClass.FX, Venue.OTC, "eurusd", null);
        assertEquals("v1:FX:OTC:EURUSD", fx.canonical());

        var metal = new InstrumentId(AssetClass.METAL, Venue.LBMA, "xauusd", null);
        assertEquals("v1:METAL:LBMA:XAUUSD", metal.canonical());
    }

    @Test
    void invalidContractsAreRejected() {
        assertThrows(IllegalArgumentException.class,
            () -> new InstrumentId(AssetClass.FUTURE, Venue.SHFE, "au", null));
        assertThrows(IllegalArgumentException.class,
            () -> new InstrumentId(AssetClass.FUTURE, Venue.SHFE, "au", "2612"));
        assertThrows(IllegalArgumentException.class,
            () -> new InstrumentId(AssetClass.EQUITY, Venue.SSE, "600519", "202612"));
        assertThrows(IllegalArgumentException.class,
            () -> new InstrumentId(AssetClass.FX, Venue.OTC, "EUR:USD", null));
    }

    @Test
    void parseRejectsMalformedInput() {
        assertThrows(IllegalArgumentException.class, () -> InstrumentId.parse(null));
        assertThrows(IllegalArgumentException.class, () -> InstrumentId.parse("EQUITY:SSE:600519"));
        assertThrows(IllegalArgumentException.class, () -> InstrumentId.parse("v1:EQUITY:SSE"));
        assertThrows(IllegalArgumentException.class,
            () -> InstrumentId.parse("v1:UNKNOWN:SSE:600519"));
    }
}
