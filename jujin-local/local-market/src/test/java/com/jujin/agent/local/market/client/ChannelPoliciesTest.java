package com.jujin.agent.local.market.client;

import com.jujin.agent.market.client.ChannelPolicies;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 渠道限流规则表 —— 它现在是**唯一来源**，所以两点必须成立：
 * <ol>
 *   <li>每个真实上游都能命中一条规则（漏配 = 用默认 50 req/s = 最容易被打爆）</li>
 *   <li>具体 host 优先于泛化后缀（`web.ifzq.gtimg.cn` 不能落到 `gtimg.cn` 的 12/s 上）</li>
 * </ol>
 */
class ChannelPoliciesTest {

    @Test
    void everyRealUpstreamHasAPolicy() {
        for (String host : new String[]{
                "qt.gtimg.cn", "ifzq.gtimg.cn", "web.ifzq.gtimg.cn", "sinajs.cn",
                "push2his.eastmoney.com", "finance.sina.com.cn", "free-api.tickflow.org",
                "push2.eastmoney.com", "datacenter-web.eastmoney.com",
                "np-anotice-stock.eastmoney.com", "cninfo.com.cn"}) {
            assertTrue(ChannelPolicies.rateFor(host) > 0,
                host + " 没有配规则 → 会落默认 50 req/s，最容易触发风控");
        }
    }

    @Test
    void unknownHostReportsMiss() {
        assertEquals(-1, ChannelPolicies.rateFor("example.invalid"));
        assertEquals(-1, ChannelPolicies.rateFor(null));
    }

    /** 东财三个子域速率不同：资金流 3/s、数据中心 2/s。 */
    @Test
    void subdomainsHaveTheirOwnRates() {
        assertEquals(3, ChannelPolicies.rateFor("push2.eastmoney.com"));
        // 实测这条渠道 61% 被 429 —— 规则必须比 20/s 保守
        assertTrue(ChannelPolicies.rateFor("free-api.tickflow.org") <= 5,
            "tickflow 实测被限得很紧，速率必须压到 5 以内");
        assertEquals(2, ChannelPolicies.rateFor("datacenter-web.eastmoney.com"));
    }

    /** 注册是幂等的（启动可能多次调用；测试里也会调）。 */
    @Test
    void registrationIsIdempotent() {
        int first = ChannelPolicies.registerAll(null);
        int second = ChannelPolicies.registerAll(null);
        assertEquals(first, second);
        assertTrue(first >= 8, "至少覆盖 8 个渠道");
    }

    /** 规则表规模变化必须被看见：新增渠道忘了加规则，这条会提醒。 */
    @Test
    void policyTableIsNotEmpty() {
        assertFalse(ChannelPolicies.all().isEmpty());
        ChannelPolicies.all().forEach((host, p) -> {
            assertTrue(p.ratePerSecond() > 0, host + " 速率必须为正");
            assertTrue(p.maxAttempts() >= 1, host + " 至少一次尝试");
            assertNotNull(p.channel(), host + " 必须有渠道名（观测/告警要用）");
        });
    }
}
