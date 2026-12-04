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
    /** 搜索只认自己的 key：没有 WEBSEARCH_API_KEY 就是没就绪。 */
    @Test
    void deepseekSearchNeedsItsOwnKey() {
        var withoutKey = WebSearch.pick("deepseek", "");
        assertFalse(withoutKey.ready(), "没有密钥就不能就绪");
        var r = withoutKey.search(SearchQuery.of("x"));
        assertTrue(r.failed());
        assertTrue(r.note().contains("WEBSEARCH_API_KEY"), "错误串要指向正确的键：" + r.note());

        assertTrue(WebSearch.pick("deepseek", "k").ready());
    }


    /** 账户自己的搜索 key 也要算就绪；未配置回落全局。 */
    @Test
    void accountKeyMakesSearchReadyWithoutGlobalKey() {
        var ws = new WebSearch("deepseek", "", "https://api.deepseek.com",
            (account, key) -> "alpha".equals(account) ? "account-search-key-123456" : null);

        assertFalse(ws.ready(), "全局没 key 且无账户上下文 → 未就绪");
        assertFalse(ws.ready("beta"), "没配 key 的账户回落全局（仍为空）");
        assertTrue(ws.ready("alpha"), "账户自己的 key 必须让它就绪");
        assertEquals("deepseek", ws.providerId("alpha"));
    }

    /** provider=none 不会因为账户填了 key 就复活：开关仍然是全局的。 */
    @Test
    void accountKeyDoesNotOverrideDisabledProvider() {
        var ws = new WebSearch("none", "", "https://api.deepseek.com",
            (account, key) -> "account-search-key-123456");
        assertFalse(ws.ready("alpha"), "WEBSEARCH_PROVIDER=none 时账户 key 不生效");
        assertEquals("none", ws.providerId("alpha"));
    }

    /** 账户 key 与全局相同：复用全局 provider，不额外造连接池。 */
    @Test
    void accountKeyEqualToGlobalReusesGlobalProvider() {
        var ws = new WebSearch("deepseek", "same-key-123456", "https://api.deepseek.com",
            (account, key) -> "same-key-123456");
        assertTrue(ws.ready("alpha"));
        assertEquals("deepseek", ws.providerId("alpha"));
    }
}
