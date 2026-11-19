package com.jujin.agent.content;

import com.jujin.agent.content.search.WebSearch;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * DeepSeek 搜索/抓取的凭据解析：自己的 key 优先，只有 LLM 也在 DeepSeek 官方时才复用。
 *
 * <p>这条规则是踩过的坑：本机 LLM 可能指向别家网关（如 Xiaomi MiMo），
 * 无条件复用 LLM key 会把别家的密钥发给 api.deepseek.com —— 401，而且是在运行时才暴露。
 */
class DeepSeekCredentialsTest {

    @Test
    void ownKeyWins() {
        assertEquals("search-key",
            DeepSeekCredentials.key("search-key", "llm-key", "https://api.xiaomimimo.com/v1"));
    }

    @Test
    void reusesLlmKeyWhenLlmIsOfficialDeepSeek() {
        // 未设置 LLM_BASE_URL = 官方默认网关
        assertEquals("llm-key", DeepSeekCredentials.key("", "llm-key", ""));
        assertEquals("llm-key", DeepSeekCredentials.key(null, "llm-key", "https://api.deepseek.com/v1"));
        assertEquals("llm-key", DeepSeekCredentials.key(" ", " llm-key ", "https://api.deepseek.com"));
    }

    @Test
    void neverSendsForeignKeyToDeepSeek() {
        assertEquals("", DeepSeekCredentials.key("", "mimo-key", "https://api.xiaomimimo.com/v1"));
        assertEquals("", DeepSeekCredentials.key("", "mimo-key", "https://gateway.example.com/v1"));
    }

    @Test
    void baseUrlPrefersOwnThenOfficialLlmThenDefault() {
        assertEquals("https://proxy.example.com",
            DeepSeekCredentials.baseUrl("https://proxy.example.com", "https://api.deepseek.com"));
        assertEquals("https://api.deepseek.com/v1",
            DeepSeekCredentials.baseUrl("", "https://api.deepseek.com/v1"),
            "官方 LLM 地址原样复用（provider 自己处理 /v1）");
        assertEquals("https://api.deepseek.com",
            DeepSeekCredentials.baseUrl("", "https://api.xiaomimimo.com/v1"),
            "别家网关不能当 DeepSeek 的 base");
        assertEquals("https://api.deepseek.com", DeepSeekCredentials.baseUrl(null, null));
    }

    /** 搜索**不参与**复用：只认自己的 WEBSEARCH_API_KEY。 */
    @Test
    void webSearchNeverBorrowsTheLlmKey() {
        var noKey = new WebSearch("deepseek", "", "https://api.deepseek.com");
        assertEquals("deepseek", noKey.providerId());
        assertFalse(noKey.ready(), "没有 WEBSEARCH_API_KEY 就是未就绪，哪怕 LLM 也是 DeepSeek");

        var withKey = new WebSearch("deepseek", "search-key", "https://api.deepseek.com");
        assertTrue(withKey.ready());
    }
}
