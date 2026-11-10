package com.jujin.agent.abilities.web;

import com.jujin.agent.content.docs.DocSearchStore;
import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.fetch.WebFetcher;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.ToolSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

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
        var docs = new DocumentStore(homeDir);
        return new WebAbility(new WebFetcher(), docs, new DocSearchStore(docs), new com.jujin.agent.content.search.WebSearch("", ""), new com.jujin.agent.content.search.SiteRegistry(java.util.Map.of()));
    }

    private static ToolRegistry reg(Path homeDir) {
        var r = new ToolRegistry();
        tools(homeDir).registerInto(r);
        return r;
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

        String local = r.invoke("web_fetch", Map.of("url", "http://127.0.0.1:8080/api/secret"));
        assertTrue(local.contains("被拒绝"), local);
        assertTrue(local.contains("127.0.0.1"), local);

        String meta = r.invoke("web_fetch", Map.of("url", "http://169.254.169.254/latest/meta-data/"));
        assertTrue(meta.contains("被拒绝"), meta);

        String file = r.invoke("web_fetch", Map.of("url", "file:///etc/passwd"));
        assertTrue(file.contains("被拒绝"), file);
        assertTrue(file.contains("http"), "要说明只允许 http/https: " + file);
    }

    /** web_search 未接 provider → 显式降级并给替代路径（不得静默返回空）。 */
    @Test
    void webSearch_notConfigured_isExplicit(@TempDir Path homeDir) {
        String out = reg(homeDir).invoke("web_search", Map.of("query", "茅台"));
        assertTrue(out.contains("未配置"), out);
        assertTrue(out.contains("search_news"), "要给替代方案: " + out);
        assertTrue(out.contains("web_fetch"), "要给替代方案: " + out);
    }

    @Test
    void docSearch_emptyCorpus_saysSo(@TempDir Path homeDir) {
        String out = reg(homeDir).invoke("doc_search", Map.of("query", "茅台"));
        assertTrue(out.contains("语料为空"), out);
    }

    @Test
    void docSearch_findsMaterializedContent(@TempDir Path homeDir) {
        var docs = new DocumentStore(homeDir);
        docs.materialize(DocumentStore.Kind.WEB, "https://ex.example/news",
            "某页标题", "公司公告：控股股东拟减持不超过百分之二", false, "2024-06-01");
        var r = new ToolRegistry();
        new WebAbility(new WebFetcher(), docs, new DocSearchStore(docs), new com.jujin.agent.content.search.WebSearch("", ""), new com.jujin.agent.content.search.SiteRegistry(java.util.Map.of())).registerInto(r);

        String out = r.invoke("doc_search", Map.of("query", "减持"));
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
}
