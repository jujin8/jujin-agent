package com.jujin.agent.content.search;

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

        var reg = new SiteRegistry(home);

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

        var reg = new SiteRegistry(home);

        assertTrue(reg.find("bad").isEmpty(), "声明与模板不一致的那条被拒");
        assertTrue(reg.find("good").isPresent());
    }

    @Test
    void missingConfigFallsBackToBuiltIns(@TempDir Path home) {
        var reg = new SiteRegistry(home);
        assertTrue(reg.find("eastmoney").isPresent());
    }
}
