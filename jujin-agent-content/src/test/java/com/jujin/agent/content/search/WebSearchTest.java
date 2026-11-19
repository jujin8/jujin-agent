package com.jujin.agent.content.search;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** provider 选择与降级 —— 这决定了模型看到的是"没配"还是"没有结果"。 */
class WebSearchTest {

    @Test
    void noConfig_degradesExplicitly_notSilently() {
        var ws = new WebSearch("", "", "https://api.deepseek.com");

        var r = ws.search(SearchQuery.of("央行 降准"));

        assertEquals("none", r.provider());
        assertTrue(r.failed(), "未配置必须标记为失败，否则调用方会当成'没有结果'");
        assertTrue(r.hits().isEmpty());
        assertTrue(r.note().contains("WEBSEARCH_PROVIDER"), r.note());
        assertTrue(r.note().contains("web_fetch"), "降级说明必须给出替代路径: " + r.note());
    }

    @Test
    void knownProviders_areSelectedByName() {
        assertEquals("tavily", WebSearch.pick("tavily", "k").id());
        assertEquals("brave", WebSearch.pick(" Brave ", "k").id(), "大小写与空白要容错");
        assertTrue(WebSearch.pick("tavily", "k").ready());
        assertFalse(WebSearch.pick("tavily", "").ready(), "没密钥就是没就绪");
    }

    @Test
    void unknownProvider_saysSoInsteadOfPretending() {
        var r = WebSearch.pick("bogus", "k").search(SearchQuery.of("x"));
        assertTrue(r.failed());
        assertEquals("none", r.provider());
        assertTrue(r.note().contains("bogus"), r.note());
    }

    /** site 是**域名**，拼成 site: 运算符交给 provider —— 与 cindy 的 query 驱动一致。 */
    @Test
    void siteBecomesSearchOperator_notARegistryId() {
        assertEquals("央行降准 site:gov.cn", SearchQuery.of("央行降准", 5, "gov.cn").effectiveTerm());
        assertEquals("央行降准", SearchQuery.of("央行降准", 5, null).effectiveTerm());
        assertNull(SearchQuery.of("x", 5, "").site(), "空串等同于不限站点");
    }

    /** provider 抛异常也不能让工具炸：工具层只返回文本。 */
    @Test
    void providerThrowing_isCaught() {
        SearchProvider boom = new SearchProvider() {
            @Override public String id() { return "boom"; }
            @Override public boolean ready() { return true; }
            @Override public SearchResult search(SearchQuery q) { throw new IllegalStateException("炸了"); }
        };
        var r = new WebSearch(boom).search(SearchQuery.of("x"));
        assertTrue(r.failed());
        assertTrue(r.note().contains("炸了"), r.note());
    }
    /**
     * provider 装配只认传入的 key；"能否复用 LLM key"由构造器按网关判定
     * （见 {@link com.jujin.agent.content.DeepSeekCredentialsTest}）。
     */
    @Test
    void deepseekSearchNeedsItsOwnKey() {
        var withoutKey = WebSearch.pick("deepseek", "");
        assertFalse(withoutKey.ready(), "没有密钥就不能就绪");
        var r = withoutKey.search(SearchQuery.of("x"));
        assertTrue(r.failed());
        assertTrue(r.note().contains("WEBSEARCH_API_KEY"), "错误串要指向正确的键：" + r.note());
        assertTrue(r.note().contains("LLM_API_KEY"), "同厂 LLM 可复用，错误串要说明：" + r.note());

        assertTrue(WebSearch.pick("deepseek", "k").ready());
    }

}
