package com.jujin.agent.content.search;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * provider 方言 → 统一命中 —— 这层不碰网络，所以行为可以钉死。
 *
 * <p>搜索 provider 的线上行为受配额/区域/限流影响，很难在单测里复现；
 * 但"拿到这段 JSON 会不会解析成错的数据"是确定的，那部分必须测。
 */
class SearchParsingTest {

    @Test
    void tavilyBody_mapsTitleUrlSnippet() {
        String body = """
            {"results":[
              {"title":"央行降准","url":"https://example.gov.cn/a","content":"释放长期资金","score":0.91},
              {"title":"","url":"https://example.com/b","content":"无标题也要给出链接"}
            ]}
            """;

        List<SearchHit> hits = Hits.fromTavily(body, 8);

        assertEquals(2, hits.size());
        assertEquals("央行降准", hits.get(0).title());
        assertEquals("https://example.gov.cn/a", hits.get(0).url());
        assertEquals("释放长期资金", hits.get(0).snippet());
        assertEquals(0.91, hits.get(0).score(), 1e-9);
        // 标题为空时回落成 URL —— 不能给模型一条"没有标题"的条目
        assertEquals("https://example.com/b", hits.get(1).title());
    }

    @Test
    void braveBody_mapsWebResults() {
        String body = """
            {"web":{"results":[
              {"title":"研报","url":"https://example.com/r","description":"摘要文字","page_age":"2026-11-01T00:00:00Z"}
            ]}}
            """;

        List<SearchHit> hits = Hits.fromBrave(body, 8);

        assertEquals(1, hits.size());
        assertEquals("研报", hits.get(0).title());
        assertEquals("摘要文字", hits.get(0).snippet());
        assertNotNull(hits.get(0).publishedAt());
    }

    /** 没有 url 的条目要丢掉：它无法被后续 web_fetch 使用，留着只会让模型去编链接。 */
    @Test
    void entriesWithoutUrl_areDropped() {
        String body = """
            {"results":[{"title":"只有标题","content":"x"},{"title":"好","url":"https://ok.example"}]}
            """;
        List<SearchHit> hits = Hits.fromTavily(body, 8);
        assertEquals(1, hits.size());
        assertEquals("https://ok.example", hits.get(0).url());
    }

    /** limit 是硬上限：provider 给多了也不许多返回。 */
    @Test
    void limitIsEnforced() {
        String body = """
            {"results":[{"url":"https://a"},{"url":"https://b"},{"url":"https://c"}]}
            """;
        assertEquals(2, Hits.fromTavily(body, 2).size());
    }

    /** 时间解析不出来就当没有 —— 不编时间。 */
    @Test
    void unparsableDate_becomesNull() {
        String body = """
            {"web":{"results":[{"url":"https://a","page_age":"昨天"}]}}
            """;
        assertNull(Hits.fromBrave(body, 5).get(0).publishedAt());
    }
}
