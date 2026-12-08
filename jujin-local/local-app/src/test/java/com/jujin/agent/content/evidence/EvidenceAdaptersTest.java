package com.jujin.agent.content.evidence;

import com.jujin.agent.local.storage.content.LocalContentStores;

import com.jujin.agent.content.docs.DocSearchStore;
import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.search.SearchHit;
import com.jujin.agent.content.search.SearchQuery;
import com.jujin.agent.content.search.SearchResult;
import com.jujin.agent.content.search.WebSearch;
import com.jujin.agent.storage.evidence.EvidenceScope;
import com.jujin.agent.runtime.evidence.EvidenceSource;
import com.jujin.agent.storage.evidence.EvidenceStatus;
import com.jujin.agent.storage.evidence.SourceKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 两类来源各来一个代表：web 搜索 与 本地语料。
 *
 * <p>要钉的是"适配器不改行为"：搜索的失败分类、语料的空结果说明，都与原实现一致，
 * 只是形状变成了 {@code Evidence}。
 */
class EvidenceAdaptersTest {

    private static WebSearch provider(boolean ready, SearchResult result) {
        return new WebSearch(new com.jujin.agent.content.search.SearchProvider() {
            @Override public String id() { return ready ? "probe" : "none"; }
            @Override public boolean ready() { return ready; }
            @Override public SearchResult search(SearchQuery q) { return result; }
        });
    }

    /** web 搜索：命中 → 证据带 uri 与日期。 */
    @Test
    void webSearchMapsHitsToEvidence() {
        var hit = new SearchHit("标题", "https://ex.example/a", "摘要",
            Instant.parse("2026-11-10T00:00:00Z"), 1.0);
        var src = new WebSearchSource(provider(true, SearchResult.ok("probe", List.of(hit))));

        var r = src.retrieve(com.jujin.agent.storage.evidence.EvidenceQuery.keywords("q", 3),
            EvidenceScope.live(null, "test"));

        assertEquals(EvidenceStatus.OK, r.status());
        assertEquals("https://ex.example/a", r.items().get(0).uri());
        assertEquals(java.time.LocalDate.of(2026, 11, 10), r.items().get(0).dated());
        assertEquals(SourceKind.WEB, src.kind());
    }

    /** web 搜索：provider 未配置 → NOT_CONFIGURED（不是空结果）。 */
    @Test
    void webSearchNotConfiguredIsClassified() {
        var src = new WebSearchSource(provider(false, SearchResult.notConfigured("未配置")));
        assertFalse(src.readiness().ready());
        var r = src.retrieve(com.jujin.agent.storage.evidence.EvidenceQuery.keywords("q", 3),
            EvidenceScope.live(null, "test"));
        assertEquals(EvidenceStatus.NOT_CONFIGURED, r.status());
    }

    /** web 搜索：限流 → RATE_LIMIT（与"没搜到"分开）。 */
    @Test
    void webSearchRateLimitIsClassified() {
        var src = new WebSearchSource(provider(true, SearchResult.failed("probe", "上游限流（HTTP 429）")));
        var r = src.retrieve(com.jujin.agent.storage.evidence.EvidenceQuery.keywords("q", 3),
            EvidenceScope.live(null, "test"));
        assertEquals(EvidenceStatus.RATE_LIMIT, r.status());
    }

    /** 本地语料：命中的是**我们自己存的东西**，uri 是文档 id。 */
    @Test
    void localCorpusReturnsMaterializedDocs(@TempDir Path home) {
        var docs = LocalContentStores.documents(home);
        docs.materialize("local", DocumentStore.Kind.WEB, "https://ex.example/a", "某公告",
            "公司公告：控股股东拟减持不超过百分之二", false, "2026-11-01");
        var src = new LocalCorpusSource(new DocSearchStore(docs));

        var r = src.retrieve(new com.jujin.agent.storage.evidence.EvidenceQuery("减持", java.util.Map.of("accountId", "local"), 5),
            EvidenceScope.live(null, "test"));

        assertEquals(EvidenceStatus.OK, r.status());
        assertEquals(SourceKind.LOCAL, src.kind());
        assertTrue(r.items().get(0).uri().startsWith("WEB:") || r.items().get(0).uri().contains("ex.example"),
            "uri 要能找回原文：" + r.items().get(0).uri());
    }

    /** 本地语料空：EMPTY + 原实现的说明（"语料为空"不是"没命中"）。 */
    @Test
    void localCorpusEmptySaysWhy(@TempDir Path home) {
        var docs = LocalContentStores.documents(home);
        var src = new LocalCorpusSource(new DocSearchStore(docs));
        var r = src.retrieve(new com.jujin.agent.storage.evidence.EvidenceQuery("减持", java.util.Map.of("accountId", "local"), 5),
            EvidenceScope.live(null, "test"));
        assertEquals(EvidenceStatus.EMPTY, r.status());
        assertNotNull(r.note());
    }
}
