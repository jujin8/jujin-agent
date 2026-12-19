package com.jujin.agent.assess;

import com.jujin.agent.assess.analyst.AnalystHotMoney;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 游资分析师的**在线兜底**。
 *
 * <p>背景：诊断是"看当下"，而 `margin` / `fundflow` 两张缓存表可能根本没采过。
 * 若没有兜底，游资分析师会悄悄退化成"只能看新闻" —— 不报错、不告警，
 * 只是那一块分析质量下降，属于最难发现的一类退化。
 */
class HotMoneyOnlineFallbackTest {

    /** 缺客户端时不能抛：拿不到数据只是少一段上下文，不该让整轮诊断失败。 */
    @Test
    void fallbackWithoutClientsIsSilent() throws Exception {
        var a = new AnalystHotMoney(null, null, null);
        var m = AnalystHotMoney.class.getDeclaredMethod("onlineFallback",
            String.class, boolean.class, boolean.class);
        m.setAccessible(true);
        var out = (String) m.invoke(a, "600519", true, true);
        assertEquals("", out, "没有客户端时返回空串，不能抛异常");
    }

    /** 两个客户端都不缺时才可能取到内容（这里只断言不炸、且是字符串）。 */
    @Test
    @Tag("network")
    void fallbackReturnsTextWhenClientsPresent() throws Exception {
        var gw = new com.jujin.agent.market.client.DefaultHttpGateway(1, 200);
        var ff = new com.jujin.agent.market.client.FundFlowClient(gw,
            new com.jujin.agent.market.client.EastMoneyRateLimiter(gw, 2000));
        var mc = new com.jujin.agent.market.client.MarginClient(gw);
        var a = new AnalystHotMoney(null, null, null, ff, mc);
        var m = AnalystHotMoney.class.getDeclaredMethod("onlineFallback",
            String.class, boolean.class, boolean.class);
        m.setAccessible(true);
        var out = (String) m.invoke(a, "600519", true, true);
        assertNotNull(out);
        // 网络可能不通：允许为空，但绝不允许 "null%" 这类脏字符串进 prompt
        assertFalse(out.contains("null%"), "null 字段不能原样拼进上下文: " + out);
    }
}
