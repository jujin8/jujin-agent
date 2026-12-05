package com.jujin.agent.market.client;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

class MarginValuationClientTest {

    @Test
    void marginParsesRowsConvertsYiAndOrdersAscending() throws Exception {
        var body = """
            {"result":{"data":[
              {"DATE":"2026-12-05 00:00:00","SECNAME":"贵州茅台","RZYE":100000000,
               "RZMRE":200000000,"RZCHE":50000000,"RZJME":150000000,
               "RZJME3D":300000000,"RZJME5D":400000000,"RZJME10D":500000000,
               "RZYEZB":1.23,"RQYE":10000000,"RQYL":1000,"RQMCL":20000000},
              {"DATE":"2026-12-04 00:00:00","SECNAME":"贵州茅台","RZYE":90000000}
            ]}}
            """;
        var client = new MarginClient(new StubHttpGateway(200, body));
        var rows = client.fetch("600519", 10);
        assertEquals(2, rows.size());
        assertEquals("2026-12-04", rows.getFirst().date().toString());
        assertEquals("2026-12-05", rows.getLast().date().toString());
        assertEquals(new BigDecimal("1.0000"), rows.getLast().financeBal());
        assertEquals(new BigDecimal("1.5000"), rows.getLast().financeNetBuy());
        assertEquals(new BigDecimal("1.23"), rows.getLast().ratioPct());
    }

    @Test
    void marginReturnsEmptyOnHttpErrorOrBadJson() throws Exception {
        assertThrows(java.io.IOException.class,
            () -> new MarginClient(new StubHttpGateway(500, "{}")).fetch("600519", 5));
        assertTrue(new MarginClient(new StubHttpGateway(200, "not json")).fetch("600519", 5).isEmpty());
    }

    @Test
    void valuationParsesAndLimitsRows() throws Exception {
        var body = """
            {"result":{"data":[
              {"TRADE_DATE":"2026-12-05","PE_TTM":20.5,"PB_MRQ":3.2,"PS_TTM":8.1,
               "PCF_OCF_TTM":15.0,"TOTAL_MARKET_CAP":2500000000000},
              {"TRADE_DATE":"2026-12-04","PE_TTM":20.0,"PB_MRQ":3.1}
            ]}}
            """;
        var client = new ValuationClient(new StubHttpGateway(200, body));
        var rows = client.fetch("600519", 10);
        assertEquals(2, rows.size());
        assertEquals("2026-12-04", rows.getFirst().date().toString());
        assertEquals(new BigDecimal("20.5"), rows.getLast().peTtm());
        assertEquals(new BigDecimal("2500000000000"), rows.getLast().totalMcap());
        assertEquals(1, client.fetch("600519", 1).size());
        assertThrows(java.io.IOException.class,
            () -> new ValuationClient(new StubHttpGateway(503, "")).fetch("600519", 5));
    }
}
