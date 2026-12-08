package com.jujin.agent.local.storage.db;

import com.jujin.agent.account.store.AccountSecretsStore;

import com.jujin.agent.storage.secret.AccountSecretKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 账户密钥表的三条硬约束：**账户之间隔离、覆盖写、删除即回落**。
 *
 * <p>这张表是"每个用户用自己的 key"的唯一落盘处；串账户的代价是花错别人的额度。
 */
class AccountSecretsStoreTest {

    @TempDir
    Path home;

    private AccountSecretsStore store() {
        return new AccountSecretsStore(new AccountDatabases(home.resolve("data")));
    }

    @Test
    void valuesAreIsolatedPerAccountAndPerKey() {
        var store = store();

        store.put("alpha", AccountSecretKeys.LLM_API_KEY, "alpha-llm-123456");
        store.put("beta", AccountSecretKeys.LLM_API_KEY, "beta-llm-123456");
        store.put("alpha", AccountSecretKeys.WEBSEARCH_API_KEY, "alpha-search-123456");

        assertEquals("alpha-llm-123456",
            store.find("alpha", AccountSecretKeys.LLM_API_KEY).orElseThrow());
        assertEquals("beta-llm-123456",
            store.find("beta", AccountSecretKeys.LLM_API_KEY).orElseThrow());
        assertEquals("alpha-search-123456",
            store.find("alpha", AccountSecretKeys.WEBSEARCH_API_KEY).orElseThrow());
        assertTrue(store.find("alpha", AccountSecretKeys.WEBFETCH_API_KEY).isEmpty(),
            "没写的键必须返回 empty，不能是空串");
        assertTrue(store.find("gamma", AccountSecretKeys.LLM_API_KEY).isEmpty());
    }

    @Test
    void putOverwritesAndClearOnlyTouchesOneKey() {
        var store = store();
        store.put("alpha", AccountSecretKeys.LLM_API_KEY, "old-key-123456");
        store.put("alpha", AccountSecretKeys.WEBFETCH_API_KEY, "fetch-key-123456");
        store.put("alpha", AccountSecretKeys.LLM_API_KEY, "new-key-123456");

        assertEquals("new-key-123456",
            store.find("alpha", AccountSecretKeys.LLM_API_KEY).orElseThrow());

        store.clear("alpha", AccountSecretKeys.LLM_API_KEY);
        assertTrue(store.find("alpha", AccountSecretKeys.LLM_API_KEY).isEmpty());
        assertEquals("fetch-key-123456",
            store.find("alpha", AccountSecretKeys.WEBFETCH_API_KEY).orElseThrow(),
            "清除一个键不能碰同账户的其他键");
    }

    @Test
    void batchFindReturnsOnlyConfiguredKeys() {
        var store = store();
        store.put("alpha", AccountSecretKeys.LLM_API_KEY, "alpha-llm-123456");

        var found = store.find("alpha", List.of(AccountSecretKeys.LLM_API_KEY,
            AccountSecretKeys.WEBSEARCH_API_KEY));

        assertEquals(1, found.size());
        assertEquals("alpha-llm-123456", found.get(AccountSecretKeys.LLM_API_KEY));
    }

    @Test
    void blankInputsAreRejectedOnWriteAndIgnoredOnRead() {
        var store = store();
        assertThrows(IllegalArgumentException.class,
            () -> store.put("", AccountSecretKeys.LLM_API_KEY, "x"));
        assertThrows(IllegalArgumentException.class,
            () -> store.put("alpha", AccountSecretKeys.LLM_API_KEY, " "));
        assertTrue(store.find(null, AccountSecretKeys.LLM_API_KEY).isEmpty());
        assertDoesNotThrow(() -> store.clear("alpha", AccountSecretKeys.LLM_API_KEY));
    }
}
