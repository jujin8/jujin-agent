package com.jujin.agent.market.client;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

class FundFlowClientTest {

    @Test
    void parsesPush2KlineAndFormatsDirection() {
        var body = """
            {"data":{"code":"600519","name":"贵州茅台",
              "klines":["2026-12-05,123456789,1,2,3,4"]}}
            """;
        var gateway = new StubHttpGateway(200, body);
        var client = new FundFlowClient(gateway, new EastMoneyRateLimiter(gateway, 0));
        var data = client.fetch("600519");
        assertNotNull(data);
        assertEquals("600519", data.code());
        assertEquals("贵州茅台", data.name());
        assertEquals(new BigDecimal("1.23"), data.mainFlow());
        assertEquals("主力流入", data.mainDirection());
        assertFalse(FundFlowClient.format(data, null).contains("0.0亿"));
    }

    @Test
    void marketNetTreatsAllZeroAsUnavailableAndSumsSeries() {
        var zero = JsonUtils.parseArray("[\"2026-12-05,0.00,0,0\"]");
        assertNull(FundFlowClient.marketNet(zero, zero));
        var sh = JsonUtils.parseArray("[\"2026-12-05,100000000,0,0\"]");
        var sz = JsonUtils.parseArray("[\"2026-12-05,200000000,0,0\"]");
        assertEquals(new BigDecimal("3.00"), FundFlowClient.marketNet(sh, sz));
        assertEquals(new BigDecimal("100000000"), FundFlowClient.seriesNet(sh));
        assertNull(FundFlowClient.seriesNet(null));
    }

    @Test
    void fallbackReturnsNullWhenBothSourcesFail() {
        var gateway = new StubHttpGateway(500, "{}");
        var client = new FundFlowClient(gateway, new EastMoneyRateLimiter(gateway, 0));
        assertNull(client.fetch("600519"));
    }
}
