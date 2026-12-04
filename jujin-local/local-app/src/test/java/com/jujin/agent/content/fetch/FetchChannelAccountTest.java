package com.jujin.agent.content.fetch;

import com.jujin.agent.storage.secret.AccountSecretKeys;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 抓取通道的账户解析：自己的 fetch key 优先 → 官方 DeepSeek 网关时复用账户 LLM key →
 * 否则回落全局；都没有就本地兜底（不是失败）。
 */
class FetchChannelAccountTest {

    private static FetchChannel channel(String globalFetchKey, String globalLlmKey,
                                        String llmBase, String fetchBase,
                                        com.jujin.agent.storage.secret.AccountSecretLookup lookup) {
        return channel(globalFetchKey, globalLlmKey, llmBase, fetchBase, lookup, null);
    }

    private static FetchChannel channel(String globalFetchKey, String globalLlmKey,
                                        String llmBase, String fetchBase,
                                        com.jujin.agent.storage.secret.AccountSecretLookup lookup,
                                        com.jujin.agent.storage.setting.LlmGatewayLookup gateway) {
        return new FetchChannel(new WebFetcher(), "deepseek", globalFetchKey, fetchBase,
            globalLlmKey, llmBase, lookup, gateway);
    }

    @Test
    void ownFetchKeySelectsDeepSeekForThatAccountOnly() {
        var ch = channel("", "", "", "",
            (account, key) -> "alpha".equals(account)
                && AccountSecretKeys.WEBFETCH_API_KEY.equals(key)
                ? "alpha-fetch-key-123456" : null);

        assertEquals("local", ch.id(), "全局无 key → 全局通道是本地");
        assertEquals("deepseek", ch.id("alpha"));
        assertEquals("local", ch.id("beta"));
    }

    @Test
    void accountLlmKeyIsReusedOnlyForOfficialDeepSeekGateway() {
        var lookup = (com.jujin.agent.storage.secret.AccountSecretLookup)
            (account, key) -> AccountSecretKeys.LLM_API_KEY.equals(key)
                ? "account-llm-key-123456" : null;

        assertEquals("deepseek", channel("", "", "", "", lookup).id("alpha"),
            "空 LLM_BASE_URL = DeepSeek 官方，复用账户 LLM key");
        assertEquals("deepseek", channel("", "", "https://api.deepseek.com", "", lookup).id("alpha"),
            "官方域名同样复用");
        assertEquals("local", channel("", "", "https://api.mimo.example", "", lookup).id("alpha"),
            "别家网关不能把 key 发给 DeepSeek");
    }

    @Test
    void fetchKeyWinsOverLlmKeyAndGlobalIsTheFallback() {
        var lookup = (com.jujin.agent.storage.secret.AccountSecretLookup)
            (account, key) -> AccountSecretKeys.WEBFETCH_API_KEY.equals(key)
                ? "account-fetch-key-123456"
                : AccountSecretKeys.LLM_API_KEY.equals(key) ? "account-llm-key-123456" : null;

        assertEquals("deepseek", channel("", "", "", "", lookup).id("alpha"));
        // 全局 fetch key 让所有账户都有通道；账户没 key 时走全局
        assertEquals("deepseek", channel("global-fetch-key-123456", "", "", "",
            (account, key) -> null).id("beta"));
        assertEquals("deepseek", channel("", "global-llm-key-123456", "", "",
            (account, key) -> null).id());
    }

    @Test
    void localProviderIgnoresAccountKeys() {
        var ch = new FetchChannel(new WebFetcher(), "local", "", "", "", "",
            (account, key) -> "account-key-123456");
        assertEquals("local", ch.id());
        assertEquals("local", ch.id("alpha"));
    }

    @Test
    void reuseDecisionUsesTheAccountsEffectiveLlmGateway() {
        var lookup = (com.jujin.agent.storage.secret.AccountSecretLookup)
            (account, key) -> AccountSecretKeys.LLM_API_KEY.equals(key)
                ? "account-llm-key-123456" : null;

        // 全局是官方，但账户把 LLM 指到别家：绝不能把账户 key 发到 DeepSeek。
        assertEquals("local", channel("", "", "https://api.deepseek.com", "", lookup,
            account -> "https://api.mimo.example").id("alpha"));

        // 全局不是官方，但账户网关是官方：可以复用。
        assertEquals("deepseek", channel("", "", "https://api.mimo.example", "", lookup,
            account -> "https://api.deepseek.com").id("alpha"));

        // 账户有自己的 fetch key：与 LLM 网关无关，始终走 DeepSeek 抓取。
        var ownFetch = (com.jujin.agent.storage.secret.AccountSecretLookup)
            (account, key) -> AccountSecretKeys.WEBFETCH_API_KEY.equals(key)
                ? "account-fetch-key-123456" : null;
        assertEquals("deepseek", channel("", "", "https://api.mimo.example", "", ownFetch,
            account -> "https://api.mimo.example").id("alpha"));
    }
}
