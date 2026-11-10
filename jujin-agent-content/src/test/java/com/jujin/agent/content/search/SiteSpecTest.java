package com.jujin.agent.content.search;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 站点 + 参数 → URL：拼错必须报错，不许拼出一个"看起来对"的 URL。 */
class SiteSpecTest {

    private final SiteSpec site = new SiteSpec("t", "测试站",
        "https://so.example.com/s?keyword={q}&page={page}", java.util.Set.of("q", "page"));

    @Test
    void fillsAndEncodesParams() {
        assertEquals("https://so.example.com/s?keyword=%E9%99%8D%E5%87%86&page=2",
            site.resolve(Map.of("q", "降准", "page", "2")));
    }

    /** 未声明的参数直接拒绝 —— 静默忽略会拼出一个能打开但内容不对的页面。 */
    @Test
    void unknownParam_isRejected() {
        var e = assertThrows(IllegalArgumentException.class,
            () -> site.resolve(Map.of("qq", "降准")));
        assertTrue(e.getMessage().contains("qq"), e.getMessage());
        assertTrue(e.getMessage().contains("q"), "要列出可用参数: " + e.getMessage());
    }

    @Test
    void builtInSitesAreRegistered() {
        assertTrue(Sites.find("eastmoney").isPresent());
        assertTrue(Sites.ids().contains("bing"));
        assertTrue(Sites.find("nope").isEmpty());
    }
}
