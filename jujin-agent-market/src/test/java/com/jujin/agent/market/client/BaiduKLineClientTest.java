package com.jujin.agent.market.client;

import com.jujin.agent.market.client.BaiduKLineClient;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Assumptions;

class BaiduKLineClientTest {

    /**
     * 实盘集成测试 — 打百度 K 线接口。
     *
     * <p>2026-10-14 起该接口对本机 IP 返回风控响应
     * （{@code {"Result":{"code":403,"isCaptchaEnabled":true,"msg":"hit risk"}}}），
     * 已加 User-Agent 仍无效（IP 级风控，非 UA 问题）。这是"上游源不可用"而非
     * 代码缺陷，故用 {@link Assumptions} 在上游被封时跳过——与 DataFeed 把
     * "source down" 与"解析失败"分开处理的语义一致：不拿上游故障冒充本地 bug。
     */
    @Test
    void fetchesMoutaiDailyKLine() throws Exception {
        var client = new BaiduKLineClient();
        var data = client.fetchRecent("600519", 5);
        if (data.isEmpty()) {
            Assumptions.abort("百度 K 线接口当前返回风控/空响应（hit risk）— 上游源不可达，非代码缺陷");
        }
        for (var k : data) {
            System.out.println(k.date() + " O=" + k.open() + " C=" + k.close()
                + " MA5=" + k.ma5() + " MA10=" + k.ma10() + " MA20=" + k.ma20());
        }
        assertTrue(data.getFirst().close().doubleValue() > 100, "Moutai > 100");
        assertNotNull(data.getFirst().ma5(), "MA5 should be present");
    }
}
