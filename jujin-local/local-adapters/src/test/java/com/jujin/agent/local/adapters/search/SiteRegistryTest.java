package com.jujin.agent.local.adapters.search;

import com.jujin.agent.content.search.SiteRegistry;
import com.jujin.agent.content.search.SiteSpec;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 站点配方是配置驱动的：改一行 JSON 就能换站点，不用发版。 */
class SiteRegistryTest {

    @Test
    void configOverridesAndExtendsBuiltIns(@TempDir Path home) throws Exception {
        Files.writeString(home.resolve("config.json"), """
            {"websearch":{"sites":{
              "eastmoney":{"title":"东财自定义","url":"https://so.eastmoney.com/web/s?keyword={q}","params":["q"]},
              "mynews":{"title":"自建","url":"https://n.example.com/s?w={kw}&p={page}","params":["kw","page"]}
            }}}
            """);

        var reg = new SiteRegistry(new FileSiteRepository(home));

        assertEquals("东财自定义", reg.find("eastmoney").orElseThrow().title(), "同 id 覆盖内置");
        assertTrue(reg.find("mynews").isPresent(), "新 id 追加");
        assertEquals("https://n.example.com/s?w=%E9%99%8D%E5%87%86&p=1",
            reg.find("mynews").orElseThrow().resolve(Map.of("kw", "降准", "page", "1")));
        assertTrue(reg.find("bing").isPresent(), "内置的其它站点仍在");
    }

    /** 单条写坏只忽略那一条，不能拖垮整张表 —— 否则改配置就成了全有或全无。 */
    @Test
    void oneBrokenEntryDoesNotBreakTheRest(@TempDir Path home) throws Exception {
        Files.writeString(home.resolve("config.json"), """
            {"websearch":{"sites":{
              "bad":{"title":"坏了","url":"https://x.example/s?q={q}","params":["q","page"]},
              "good":{"title":"好的","url":"https://y.example/s?q={q}","params":["q"]}
            }}}
            """);

        var reg = new SiteRegistry(new FileSiteRepository(home));

        assertTrue(reg.find("bad").isEmpty(), "声明与模板不一致的那条被拒");
        assertTrue(reg.find("good").isPresent());
    }

    @Test
    void missingConfigFallsBackToBuiltIns(@TempDir Path home) {
        var reg = new SiteRegistry(new FileSiteRepository(home));
        assertTrue(reg.find("bing").isPresent());
    }

    // ── 用户配置的写路径 ────────────────────────────────────

    @Test
    void save_persistsAndReloads(@TempDir Path home) throws Exception {
        var reg = new SiteRegistry(new FileSiteRepository(home));
        reg.save(new SiteSpec("mynews", "自建站", "https://n.example.com/s?q={q}", java.util.Set.of("q")));

        // 新实例（模拟重启）能读到
        var again = new SiteRegistry(new FileSiteRepository(home));
        assertEquals("自建站", again.find("mynews").orElseThrow().title());
        assertEquals(SiteRegistry.Source.USER, again.sourceOf("mynews"));
        assertEquals(SiteRegistry.Source.BUILTIN, again.sourceOf("bing"));

        // 只动 websearch.sites —— 别的配置原样保留
        String json = Files.readString(home.resolve("config.json"));
        assertTrue(json.contains("mynews"));
    }

    @Test
    void save_keepsUnrelatedConfig(@TempDir Path home) throws Exception {
        Files.writeString(home.resolve("config.json"), """
            {"llm":{"apiKey":"secret"},"websearch":{"provider":"tavily"}}
            """);
        new SiteRegistry(new FileSiteRepository(home)).save(new SiteSpec("s1", "s1", "https://a.example/?q={q}", java.util.Set.of("q")));

        String json = Files.readString(home.resolve("config.json"));
        assertTrue(json.contains("secret"), "LLM key 不能被写丢");
        assertTrue(json.contains("tavily"), "provider 不能被写丢");
        assertTrue(json.contains("s1"));
    }

    @Test
    void remove_deletesUserEntry(@TempDir Path home) {
        var reg = new SiteRegistry(new FileSiteRepository(home));
        reg.save(new SiteSpec("tmp", "tmp", "https://t.example/?q={q}", java.util.Set.of("q")));
        assertTrue(reg.find("tmp").isPresent());

        reg.remove("tmp");

        assertTrue(new SiteRegistry(new FileSiteRepository(home)).find("tmp").isEmpty());
    }

    /** 内置条目只读 —— 界面会置灰，但接口也要拦。 */
    @Test
    void builtin_isReadOnly(@TempDir Path home) {
        var reg = new SiteRegistry(new FileSiteRepository(home));
        assertThrows(IllegalArgumentException.class,
            () -> reg.save(new SiteSpec("bing", "改它", "https://www.bing.com/search?q={q}", java.util.Set.of("q"))));
        assertThrows(IllegalArgumentException.class, () -> reg.remove("bing"));
    }

    /** 配置文件坏了就拒绝写 —— 覆盖等于替用户删掉整份配置。 */
    @Test
    void brokenConfig_refusesToWrite(@TempDir Path home) throws Exception {
        Files.writeString(home.resolve("config.json"), "{ 这不是 JSON");
        var reg = new SiteRegistry(new FileSiteRepository(home));
        var e = assertThrows(IllegalStateException.class,
            () -> reg.save(new SiteSpec("s", "s", "https://a.example/?q={q}", java.util.Set.of("q"))));
        assertTrue(e.getMessage().contains("config.json"), e.getMessage());
        assertEquals("{ 这不是 JSON", Files.readString(home.resolve("config.json")), "原文件必须原样保留");
    }
}
