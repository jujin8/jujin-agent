package com.jujin.agent.market.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TickerResolverTest {

    @Test
    void resolvesCodesPrefixesSuffixesAndNames() {
        assertEquals("600519", TickerResolver.resolve("600519"));
        assertEquals("600519", TickerResolver.resolve("SH600519"));
        assertEquals("600519", TickerResolver.resolve("600519.SH"));
        assertEquals("600519", TickerResolver.resolve("贵州茅台"));
        assertEquals("000858", TickerResolver.resolve("五粮"));
        assertNull(TickerResolver.resolve("不存在的股票"));
        assertNull(TickerResolver.resolve(null));
    }

    @Test
    void cacheIsLazyAndDoesNotOverwriteSeed() {
        TickerResolver.cache("测试股票", "123456");
        assertEquals("123456", TickerResolver.resolve("测试股票"));
        TickerResolver.cache("贵州茅台", "999999");
        assertEquals("600519", TickerResolver.resolve("贵州茅台"));
        assertTrue(TickerResolver.allNames().contains("贵州茅台"));
    }
}
