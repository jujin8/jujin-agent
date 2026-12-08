package com.jujin.agent.abilities.web;

import com.jujin.agent.local.storage.content.LocalContentStores;

import com.jujin.agent.content.docs.DocSearchStore;
import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.fetch.WebFetcher;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.core.ToolSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 网络/文档工具 —— **失败要说清是哪种失败**。
 *
 * <p>「被安全闸拒绝」「抓取超时」「语料没命中」「索引读不出来」是四件不同的事，
 * 回给模型的话必须不同。把它们混成一句，模型会把"抓不到"当成"这事没发生"。
 *
 * <p>这里全部离线：SSRF 拒绝发生在任何网络动作之前；doc_search 走本地语料。
 */
class WebAbilityTest {

    private static WebAbility tools(Path homeDir) {
        var docs = LocalContentStores.documents(homeDir);
        return new WebAbility(new com.jujin.agent.content.search.WebSearch("", "", "https://api.deepseek.com"),
            com.jujin.agent.content.fetch.FetchChannel.localOnly(new WebFetcher()),
            new DocSearchStore(docs),
            new com.jujin.agent.content.search.SiteRegistry(java.util.Map.of()), docs);
    }

    private static ToolRegistry reg(Path homeDir) {
        var r = new ToolRegistry();
        register(r, tools(homeDir));
        return r;
    }

    private static void register(ToolRegistry reg, WebAbility ability) {
        reg.registerAll(ability.toolsFor(
            com.jujin.agent.runtime.tool.AbilityContext.local("CN")));
    }

    private static void register(ToolRegistry reg, WebAbility ability,
                                 com.jujin.agent.runtime.evidence.EvidenceLedger ledger) {
        reg.registerAll(ability.toolsFor(
            com.jujin.agent.runtime.tool.AbilityContext.local("CN"), ledger));
    }

    @Test
    void registersThreeTools(@TempDir Path homeDir) {
        assertEquals(List.of("web_fetch", "doc_search", "web_search"),
            reg(homeDir).specs().stream().map(ToolSpec::name).toList());
    }

    /** 安全闸在**任何网络动作之前**拒绝，并把原因回给模型（它可据此换 URL）。 */
    @Test
    void webFetch_blocksInternalUrlsWithReason(@TempDir Path homeDir) {
        var r = reg(homeDir);

        assertEquals(ToolStatus.FAILED,
            r.invoke("web_fetch", Map.of("url", "http://127.0.0.1:8080/api/secret")).status());
        String local = r.invoke("web_fetch", Map.of("url", "http://127.0.0.1:8080/api/secret")).text();
        assertTrue(local.contains("被拒绝"), local);
        assertTrue(local.contains("127.0.0.1"), local);

        String meta = r.invoke("web_fetch", Map.of("url", "http://169.254.169.254/latest/meta-data/")).text();
        assertTrue(meta.contains("被拒绝"), meta);

        String file = r.invoke("web_fetch", Map.of("url", "file:///etc/passwd")).text();
        assertTrue(file.contains("被拒绝"), file);
        assertTrue(file.contains("http"), "要说明只允许 http/https: " + file);
    }

    /** web_search 没有可用密钥 → 显式降级并给替代路径（不得静默返回空）。 */
    @Test
    void webSearch_notConfigured_isExplicit(@TempDir Path homeDir) {
        var r = reg(homeDir);
        assertEquals(ToolStatus.FAILED,
            r.invoke("web_search", Map.of("query", "茅台")).status(), "无密钥无兜底 → FAILED");
        String out = r.invoke("web_search", Map.of("query", "茅台")).text();
        assertTrue(out.contains("没有可用"), out);
        assertTrue(out.contains("search_news"), "要给替代方案: " + out);
        assertTrue(out.contains("web_fetch"), "要给替代方案: " + out);
    }

    @Test
    void docSearch_emptyCorpus_saysSo(@TempDir Path homeDir) {
        var r = reg(homeDir);
        assertEquals(ToolStatus.OK,
            r.invoke("doc_search", Map.of("query", "茅台")).status(), "空结果仍是 OK");
        String out = r.invoke("doc_search", Map.of("query", "茅台")).text();
        assertTrue(out.contains("语料为空"), out);
    }

    @Test
    void docSearch_findsMaterializedContent(@TempDir Path homeDir) {
        var docs = LocalContentStores.documents(homeDir);
        docs.materialize("local", DocumentStore.Kind.WEB, "https://ex.example/news",
            "某页标题", "公司公告：控股股东拟减持不超过百分之二", false, "2024-06-01");
        var r = new ToolRegistry();
        register(r, new WebAbility(new com.jujin.agent.content.search.WebSearch("", "", "https://api.deepseek.com"),
            com.jujin.agent.content.fetch.FetchChannel.localOnly(new WebFetcher()),
            new DocSearchStore(docs),
            new com.jujin.agent.content.search.SiteRegistry(java.util.Map.of()), docs));;

        String out = r.invoke("doc_search", Map.of("query", "减持")).text();
        assertTrue(out.contains("[E1]"), "证据要带编号，模型才引得动：" + out);
        assertTrue(out.contains("https://ex.example/news"), out);
        assertTrue(out.contains("2024-06-01"), "命中必须带日期: " + out);
        assertTrue(out.contains("摘要"), out);
    }

    /** 参数 schema 必须完整（名字错/漏 required → 模型永远调不对）。 */
    @Test
    void schemasAreComplete(@TempDir Path homeDir) {
        for (var spec : reg(homeDir).specs()) {
            assertFalse(spec.description().isBlank(), spec.name() + " 缺说明");
            assertEquals("object", spec.parametersSchema().get("type"));
            @SuppressWarnings("unchecked")
            var props = (Map<String, Object>) spec.parametersSchema().get("properties");
            assertFalse(props.isEmpty() || spec.name().equals("web_search") == false && props.isEmpty(),
                spec.name() + " 应有参数声明");
        }
    }
    // ── web_search：没有 key 时的内置 Bing 兜底 ──────────────

    /** 没有可用密钥：抓内置 Bing 配方兜底，并且**说清自己是什么**（搜索页，不是结构化结果）。 */
    @Test
    void webSearch_withoutProvider_fallsBackToBingRecipe(@TempDir Path homeDir) {
        var docs = LocalContentStores.documents(homeDir);
        // 回环地址会被 SsrfGuard 拦下 —— 离线、快速，且能证明真的走到了兜底分支
        var sites = new com.jujin.agent.content.search.SiteRegistry(Map.of("bing",
            new com.jujin.agent.content.search.SiteSpec("bing", "Bing",
                "http://127.0.0.1:1/search?q={q}", Set.of("q"))));
        var r = new ToolRegistry();
        register(r, new WebAbility(new com.jujin.agent.content.search.WebSearch("", "", "https://api.deepseek.com"),
            com.jujin.agent.content.fetch.FetchChannel.localOnly(new WebFetcher()),
            new DocSearchStore(docs), sites, docs));;

        assertEquals(ToolStatus.FAILED,
            r.invoke("web_search", Map.of("query", "北京银行 601169")).status(),
            "兜底抓取被拦 → FAILED");
        String out = r.invoke("web_search", Map.of("query", "北京银行 601169")).text();

        assertTrue(out.contains("没有可用的 DeepSeek 搜索密钥"), out);
        assertTrue(out.contains("内置 Bing"), out);
        assertTrue(out.contains("抓取被拒绝"), "回环地址必须在发起网络前被拦下：" + out);
    }

    /** 连兜底站点都没有：给出替代工具，而不是一句"未配置"了事。 */
    @Test
    void webSearch_withoutProvider_andNoSite_pointsAtAlternatives(@TempDir Path homeDir) {
        String out = reg(homeDir).invoke("web_search", Map.of("query", "央行降准")).text();
        assertTrue(out.contains("没有可用"), out);
        assertTrue(out.contains("search_news") || out.contains("web_fetch"), out);
    }

    /** 配了 provider 就不兜底：走 provider，且不掺 Bing 字样（失败也不偷偷换路）。 */
    @Test
    void webSearch_withProviderConfigured_doesNotFallBack() {
        var provider = new com.jujin.agent.content.search.SearchProvider() {
            @Override public String id() { return "probe"; }
            @Override public boolean ready() { return true; }
            @Override public com.jujin.agent.content.search.SearchResult search(
                    com.jujin.agent.content.search.SearchQuery q) {
                return com.jujin.agent.content.search.SearchResult.ok("probe",
                    List.of(com.jujin.agent.content.search.SearchHit.of(
                        "某条结果", "https://ex.example/a", "摘要")));
            }
        };
        var r = new ToolRegistry();
        register(r, new WebAbility(new com.jujin.agent.content.search.WebSearch(provider),
            com.jujin.agent.content.fetch.FetchChannel.localOnly(new WebFetcher()),
            null, new com.jujin.agent.content.search.SiteRegistry(Map.of()), null));;

        assertEquals(ToolStatus.OK, r.invoke("web_search", Map.of("query", "任何词")).status());
        String out = r.invoke("web_search", Map.of("query", "任何词")).text();

        assertTrue(out.contains("[E1]"), "搜索结果要编号：" + out);
        assertTrue(out.contains("来源：外部搜索（probe）"), out);
        assertFalse(out.contains("Bing"), "配了 provider 就不该走兜底：" + out);
    }

    /** 搜索成功但没有命中 → OK（空结果不是失败）。 */
    @Test
    void webSearch_emptyIsOk() {
        var provider = new com.jujin.agent.content.search.SearchProvider() {
            @Override public String id() { return "probe"; }
            @Override public boolean ready() { return true; }
            @Override public com.jujin.agent.content.search.SearchResult search(
                    com.jujin.agent.content.search.SearchQuery q) {
                return com.jujin.agent.content.search.SearchResult.ok("probe", List.of());
            }
        };
        var r = new ToolRegistry();
        register(r, new WebAbility(new com.jujin.agent.content.search.WebSearch(provider),
            com.jujin.agent.content.fetch.FetchChannel.localOnly(new WebFetcher()),
            null, new com.jujin.agent.content.search.SiteRegistry(Map.of()), null));;

        var result = r.invoke("web_search", Map.of("query", "没有这个词"));
        assertEquals(ToolStatus.OK, result.status());
        assertTrue(result.text().contains("没有命中"), result.text());
    }

    /** provider 报错 → FAILED，不能与"没命中"混同。 */
    @Test
    void webSearch_providerFailureIsFailed() {
        var provider = new com.jujin.agent.content.search.SearchProvider() {
            @Override public String id() { return "probe"; }
            @Override public boolean ready() { return true; }
            @Override public com.jujin.agent.content.search.SearchResult search(
                    com.jujin.agent.content.search.SearchQuery q) {
                return com.jujin.agent.content.search.SearchResult.failed("probe", "上游 503");
            }
        };
        var r = new ToolRegistry();
        register(r, new WebAbility(new com.jujin.agent.content.search.WebSearch(provider),
            com.jujin.agent.content.fetch.FetchChannel.localOnly(new WebFetcher()),
            null, new com.jujin.agent.content.search.SiteRegistry(Map.of()), null));;

        var result = r.invoke("web_search", Map.of("query", "任何词"));
        assertEquals(ToolStatus.FAILED, result.status());
    }

    /** 带 run 级账本时，证据编号**跨工具调用连续**（E1 → E2），不是每次都从 E1 数。 */
    @Test
    void evidenceIdsContinueAcrossToolCalls(@TempDir Path homeDir) {
        var hitFor = new java.util.function.Function<String,
            com.jujin.agent.content.search.SearchHit>() {
            @Override public com.jujin.agent.content.search.SearchHit apply(String query) {
                return new com.jujin.agent.content.search.SearchHit("标题",
                    "https://ex.example/" + query, "摘要",
                    java.time.Instant.parse("2026-11-10T00:00:00Z"), 1.0);
            }
        };
        var ws = new com.jujin.agent.content.search.WebSearch(
            new com.jujin.agent.content.search.SearchProvider() {
                @Override public String id() { return "probe"; }
                @Override public boolean ready() { return true; }
                @Override public com.jujin.agent.content.search.SearchResult search(
                        com.jujin.agent.content.search.SearchQuery q) {
                    return com.jujin.agent.content.search.SearchResult.ok("probe",
                        List.of(hitFor.apply(q.term())));
                }
            });
        var docs = LocalContentStores.documents(homeDir);
        var reg = new ToolRegistry();
        var ledger = new com.jujin.agent.runtime.evidence.EvidenceLedger();
        register(reg, new WebAbility(ws,
            com.jujin.agent.content.fetch.FetchChannel.localOnly(new WebFetcher()),
            new DocSearchStore(docs),
            new com.jujin.agent.content.search.SiteRegistry(java.util.Map.of()), docs), ledger);

        String first = reg.invoke("web_search", Map.of("query", "一")).text();
        String second = reg.invoke("web_search", Map.of("query", "二")).text();

        assertTrue(first.contains("[E1]"), first);
        assertTrue(second.contains("[E2]"), "第二次调用应接着编号：" + second);
        assertEquals(2, ledger.size());
    }

    /** 没有通用搜索时，**先落财经新闻源**（免费、带日期），再落抓搜索页。 */
    @Test
    void webSearchFallsBackToFinanceNewsBeforeBing(@TempDir Path homeDir) {
        var docs = LocalContentStores.documents(homeDir);
        var news = new com.jujin.agent.runtime.evidence.EvidenceSource() {
            @Override public String id() { return "news:finance"; }
            @Override public com.jujin.agent.storage.evidence.SourceKind kind() {
                return com.jujin.agent.storage.evidence.SourceKind.WEB;
            }
            @Override public com.jujin.agent.storage.evidence.RetrievalMode mode() {
                return com.jujin.agent.storage.evidence.RetrievalMode.KEYWORD;
            }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.NETWORK;
            }
            @Override public com.jujin.agent.runtime.core.CostTier cost() {
                return com.jujin.agent.runtime.core.CostTier.FREE;
            }
            @Override public Readiness readiness() { return Readiness.yes(); }
            @Override public com.jujin.agent.storage.evidence.EvidenceResult retrieve(
                    com.jujin.agent.storage.evidence.EvidenceQuery q,
                    com.jujin.agent.storage.evidence.EvidenceScope s) {
                return com.jujin.agent.storage.evidence.EvidenceResult.ok(List.of(
                    new com.jujin.agent.storage.evidence.Evidence("news:finance", "某公告",
                        "https://ex.example/a", "摘要", java.time.LocalDate.of(2026, 11, 10),
                        java.time.Instant.now(), null, "东方财富", false, null)));
            }
        };
        var gw = new com.jujin.agent.runtime.evidence.EvidenceGateway(List.of(
            new com.jujin.agent.content.evidence.WebSearchSource(
                new com.jujin.agent.content.search.WebSearch("", "", "https://api.deepseek.com")),
            new com.jujin.agent.content.evidence.WebFetchSource(
                com.jujin.agent.content.fetch.FetchChannel.localOnly(new WebFetcher())),
            new com.jujin.agent.content.evidence.LocalCorpusSource(new DocSearchStore(docs)),
            news));
        var reg = new ToolRegistry();
        register(reg, new WebAbility(gw,
            new com.jujin.agent.content.search.SiteRegistry(java.util.Map.of()), docs));

        String out = reg.invoke("web_search", Map.of("query", "中远海能 公告")).text();

        assertTrue(out.contains("财经新闻源"), out);
        assertTrue(out.contains("某公告"), out);
        assertTrue(out.contains("[E1]"), out);
        assertFalse(out.contains("Bing"), "新闻源能用就不该去抓搜索页：" + out);
    }

}
