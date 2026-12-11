package com.jujin.agent.cloud;

import com.jujin.agent.content.search.EmptySiteRepository;
import com.jujin.agent.content.search.SiteRegistry;
import com.jujin.agent.content.search.SiteSpec;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * cloud site config 的边界：只提供内置站点，用户自定义站点不落盘。
 *
 * <p>这是刻意的部署决策，不是遗漏：cloud 没有 `/api/sites` 路由，也没有
 * 用户级配置存储；内置站点（当前为 Bing）足以覆盖 web_fetch 的搜索兜底。
 * 如果未来外部客户端明确需要用户自定义站点，再加持久化 port 与路由。
 */
class CloudSiteConfigTest {

    @Test
    void cloudExposesBuiltinSitesOnlyAndRejectsUserPersistence() {
        var registry = new SiteRegistry(new EmptySiteRepository());

        var entries = registry.entries();
        assertFalse(entries.isEmpty(), "cloud 仍应有内置站点");
        assertTrue(entries.stream().allMatch(e -> e.source() == SiteRegistry.Source.BUILTIN),
            "cloud 不应加载用户站点: " + entries);
        assertTrue(registry.find("bing").isPresent());

        var custom = new SiteSpec("custom", "Custom",
            "https://example.com/search?q={q}", Set.of("q"));
        assertThrows(UnsupportedOperationException.class, () -> registry.save(custom),
            "cloud 没有站点持久化，保存必须明确失败而不是静默成功");
    }
}
