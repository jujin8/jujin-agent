package com.jujin.agent.runtime.core;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AgentCitationRegistryTest {

    @Test
    void parsesNestedUrlCitationAndDeduplicatesByUrl() {
        var source = JsonUtils.parseObject("""
            {"annotations":[
              {"type":"url_citation","url_citation":{"url":"https://a.example/x","title":"甲","cited_text":"原文"}},
              {"type":"url_citation","url_citation":{"url":" https://a.example/x ","title":""}}
            ],"citations":["https://b.example/y"]}
            """);

        var citations = AgentCitationRegistry.parse(source);

        assertEquals(2, citations.size());
        assertEquals("https://a.example/x", citations.get(0).url());
        assertEquals("甲", citations.get(0).title());
        assertEquals("原文", citations.get(0).citedText());
        assertEquals("https://b.example/y", citations.get(1).url());
    }

    @Test
    void acceptsFlatObjectsAndIgnoresMalformedEntries() {
        var source = JsonUtils.parseObject("""
            {"citations":[{"url":"https://a.example","title":"A"},{"title":"无 URL"},42,null]}
            """);

        var citations = AgentCitationRegistry.parse(source);
        assertEquals(1, citations.size());
        assertEquals("A", citations.get(0).title());
    }

    @Test
    void keepsFirstNonBlankMetadataWhenSameUrlAppearsAgain() {
        var registry = new AgentCitationRegistry();
        registry.add(new AgentCitation("https://a.example", "", ""));
        registry.add(new AgentCitation("https://a.example", "标题", "正文"));
        registry.add(new AgentCitation("https://a.example", "另一个标题", "另一段"));

        var citations = registry.citations();
        assertEquals(1, citations.size());
        assertEquals("标题", citations.get(0).title());
        assertEquals("正文", citations.get(0).citedText());
    }

    @Test
    void parsesSourceCardMetadataAndPositions() {
        var source = JsonUtils.parseObject("""
            {"annotations":[{"type":"url_citation","url_citation":{
              "url":"https://a.example/x","title":"甲","cited_text":"原文",
              "site_name":"示例站","published_at":"2026-11-10","snippet":"摘要",
              "start_index":3,"end_index":9}}]}
            """);

        var citations = AgentCitationRegistry.parse(source);

        assertEquals(1, citations.size());
        var c = citations.get(0);
        assertEquals("示例站", c.siteName());
        assertEquals("2026-11-10", c.publishedAt());
        assertEquals("摘要", c.summary());
        assertEquals(3, c.startIndex());
        assertEquals(9, c.endIndex());
    }

    @Test
    void mapsRoundTripSourceCardFields() {
        var original = new AgentCitation("E1", "https://a.example/x", "甲", "原文",
            "示例站", "2026-11-10", "摘要", 3, 9);

        var restored = AgentCitationRegistry.fromMaps(
            AgentCitationRegistry.toMaps(java.util.List.of(original)));

        assertEquals(1, restored.size());
        var c = restored.get(0);
        assertEquals("E1", c.id());
        assertEquals("示例站", c.siteName());
        assertEquals("2026-11-10", c.publishedAt());
        assertEquals("摘要", c.summary());
        assertEquals(3, c.startIndex());
        assertEquals(9, c.endIndex());
    }

    @Test
    void canonicalizesWwwCaseUtmFragmentAndQueryOrder() {
        var registry = new AgentCitationRegistry();
        registry.add(new AgentCitation(
            "https://WWW.Example.com/News/1?utm_source=x&b=2&a=1#top", "甲", ""));
        registry.add(new AgentCitation(
            "https://example.com/News/1?a=1&b=2", "乙", ""));

        var citations = registry.citations();
        assertEquals(1, citations.size(), "同一页面必须合并");
        assertEquals("https://example.com/News/1?a=1&b=2", citations.get(0).url());
        assertEquals("甲", citations.get(0).title(), "首次出现的标题保留");
    }

    @Test
    void canonicalizationKeepsMeaningfulQueryAndPath() {
        assertEquals("https://a.example/Path?q=Hello",
            AgentCitationRegistry.canonicalUrl(
                "HTTPS://WWW.A.Example:443/Path?utm_medium=x&q=Hello#frag"));
        assertEquals("doc-1", AgentCitationRegistry.canonicalUrl(" doc-1 "));
        assertEquals("not a url", AgentCitationRegistry.canonicalUrl("not a url"));
    }

    @Test
    void serializesStableFieldsForEventsAndHttp() {
        var maps = AgentCitationRegistry.toMaps(java.util.List.of(
            new AgentCitation("https://a.example", "标题", "正文")));
        assertEquals(1, maps.size());
        assertEquals("https://a.example", maps.get(0).get("url"));
        assertEquals("标题", maps.get(0).get("title"));
        assertEquals("正文", maps.get(0).get("citedText"));
    }
}
