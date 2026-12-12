package com.jujin.agent.quant.portfolio;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 组合快照 codec：文件/Postgres 共用的字段映射必须真正往返。 */
class PortfolioCodecTest {

    @Test
    void roundTripsCashTradesHoldings() {
        var snapshot = new PortfolioSnapshot(new BigDecimal("123.45"),
            List.of(new Trade("2026-11-18", "600519", "贵州茅台",
                TradeDecision.BUY, 20, new BigDecimal("1680"), 100, new BigDecimal("5.2"), "回测")),
            List.of(new Holding("600519", "贵州茅台", 100,
                new BigDecimal("1680"))),
            7);

        String json = JsonUtils.toJson(PortfolioCodec.toMap(snapshot));
        var decoded = PortfolioCodec.decode(JsonUtils.parseObject(json), 7);

        assertEquals(new BigDecimal("123.45"), decoded.cash());
        assertEquals(1, decoded.trades().size());
        assertEquals(TradeDecision.BUY, decoded.trades().get(0).decision());
        assertEquals(100, decoded.trades().get(0).shares());
        assertEquals(new BigDecimal("5.2"), decoded.trades().get(0).fee());
        assertEquals(1, decoded.holdings().size());
        assertEquals(new BigDecimal("1680"), decoded.holdings().get(0).costBasis());
        assertEquals(7, decoded.version());
    }

    @Test
    void missingCashUsesInitialCash() {
        var decoded = PortfolioCodec.decode(JsonUtils.parseObject("{}"), 0);
        assertEquals(PortfolioCodec.INITIAL_CASH, decoded.cash());
        assertTrue(decoded.trades().isEmpty());
        assertTrue(decoded.holdings().isEmpty());
    }
    @Test
    void malformedTradeCollectionIsRejectedInsteadOfBecomingEmptyHistory() {
        var json = JsonUtils.parseObject("""
            {"cash":"1000000","trades":"corrupt","holdings":[]}
            """);
        var error = assertThrows(IllegalStateException.class,
            () -> PortfolioCodec.decode(json, 1));
        assertTrue(error.getMessage().contains("trades"), error.getMessage());
    }

    @Test
    void malformedHoldingCollectionIsRejectedInsteadOfBecomingEmptyPositions() {
        var json = JsonUtils.parseObject("""
            {"cash":"1000000","trades":[],"holdings":{"code":"600519"}}
            """);
        var error = assertThrows(IllegalStateException.class,
            () -> PortfolioCodec.decode(json, 1));
        assertTrue(error.getMessage().contains("holdings"), error.getMessage());
    }

    @Test
    void absentCollectionsRemainCompatibleWithLegacyEmptySnapshots() {
        var json = JsonUtils.parseObject("{\"cash\":\"1000000\"}");
        var snapshot = PortfolioCodec.decode(json, 1);
        assertTrue(snapshot.trades().isEmpty());
        assertTrue(snapshot.holdings().isEmpty());
    }

}
