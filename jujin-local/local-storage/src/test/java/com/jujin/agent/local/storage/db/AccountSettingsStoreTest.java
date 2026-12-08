package com.jujin.agent.local.storage.db;

import com.jujin.agent.account.store.AccountSettingsStore;

import com.jujin.agent.storage.setting.AccountSettingKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 账户级非密钥配置：账户/键隔离、覆盖、清理、批量读取。 */
class AccountSettingsStoreTest {

    @TempDir
    Path home;

    private AccountSettingsStore store() {
        return new AccountSettingsStore(new AccountDatabases(home.resolve("data")));
    }

    @Test
    void valuesAreIsolatedPerAccountAndPerKey() {
        var store = store();

        store.put("alpha", AccountSettingKeys.LLM_BASE_URL, "https://alpha.example/v1");
        store.put("alpha", AccountSettingKeys.LLM_FAST_MODEL, "alpha-fast");
        store.put("beta", AccountSettingKeys.LLM_BASE_URL, "https://beta.example/v1");

        assertEquals("https://alpha.example/v1",
            store.find("alpha", AccountSettingKeys.LLM_BASE_URL).orElseThrow());
        assertEquals("https://beta.example/v1",
            store.find("beta", AccountSettingKeys.LLM_BASE_URL).orElseThrow());
        assertEquals("alpha-fast",
            store.find("alpha", AccountSettingKeys.LLM_FAST_MODEL).orElseThrow());
        assertTrue(store.find("alpha", AccountSettingKeys.LLM_DEEP_MODEL).isEmpty());
        assertTrue(store.find("gamma", AccountSettingKeys.LLM_BASE_URL).isEmpty());
    }

    @Test
    void findAllReturnsOnlyConfiguredValues() {
        var store = store();
        store.put("alpha", AccountSettingKeys.LLM_BASE_URL, "https://alpha.example/v1");
        store.put("alpha", AccountSettingKeys.LLM_DEEP_MODEL, "deep-x");

        var all = store.findAll("alpha");

        assertEquals(2, all.size());
        assertEquals("https://alpha.example/v1", all.get(AccountSettingKeys.LLM_BASE_URL));
        assertEquals("deep-x", all.get(AccountSettingKeys.LLM_DEEP_MODEL));
        assertTrue(store.findAll("beta").isEmpty());
    }

    @Test
    void putOverwritesAndClearOnlyTouchesOneKey() {
        var store = store();
        store.put("alpha", AccountSettingKeys.LLM_BASE_URL, "https://old.example/v1");
        store.put("alpha", AccountSettingKeys.LLM_FAST_MODEL, "fast-a");
        store.put("alpha", AccountSettingKeys.LLM_BASE_URL, "https://new.example/v1");

        assertEquals("https://new.example/v1",
            store.find("alpha", AccountSettingKeys.LLM_BASE_URL).orElseThrow());

        store.clear("alpha", AccountSettingKeys.LLM_BASE_URL);
        assertTrue(store.find("alpha", AccountSettingKeys.LLM_BASE_URL).isEmpty());
        assertEquals("fast-a", store.find("alpha", AccountSettingKeys.LLM_FAST_MODEL).orElseThrow());
    }

    @Test
    void blankInputsAreRejectedOnWriteAndIgnoredOnRead() {
        var store = store();
        assertThrows(IllegalArgumentException.class,
            () -> store.put("", AccountSettingKeys.LLM_BASE_URL, "x"));
        assertThrows(IllegalArgumentException.class,
            () -> store.put("alpha", AccountSettingKeys.LLM_BASE_URL, " "));
        assertTrue(store.find(null, AccountSettingKeys.LLM_BASE_URL).isEmpty());
        assertTrue(store.findAll(null).isEmpty());
        assertDoesNotThrow(() -> store.clear("alpha", AccountSettingKeys.LLM_BASE_URL));
    }
}
