package com.jujin.agent.market.client;

import com.jujin.agent.market.client.MootdxClient;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mootdx 真实 TCP 行情源集成测试。
 *
 * <p>@Disabled（2026-08）：mootdx 免费服务器列表当前全部不可达
 * （All mootdx servers unreachable），网络恢复后移除注解即可回归。
 */
@Disabled("mootdx 外部 TCP 行情服务器不可达（2026-08）")
class MootdxClientTest {

    @Test
    void fetchesKLineForMoutai() throws IOException {
        var client = new MootdxClient();
        var result = client.kline("600519", MootdxClient.Period.DAILY, 5);
        assertNotNull(result);
        assertFalse(result.isEmpty(), "Should return at least one bar");
        for (var e : result) {
            System.out.println(e.date() + " O=" + e.open() + " H=" + e.high()
                + " L=" + e.low() + " C=" + e.close() + " V=" + e.volume());
        }
        // Validate: 贵州茅台 should be > 100 CNY
        assertTrue(result.getFirst().close().doubleValue() > 100,
            "茅台 close price should be > 100, got: " + result.getFirst().close());
    }
}
