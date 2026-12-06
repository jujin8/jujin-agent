package com.jujin.agent.app.settings;

import com.jujin.agent.assess.llm.LlmEndpoint;
import com.jujin.agent.assess.llm.LlmTier;
import com.jujin.agent.storage.db.AccountDatabases;
import com.jujin.agent.account.store.AccountSettingsStore;
import com.jujin.agent.storage.setting.AccountSettingKeys;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 账户 LLM 配置的解析规则：账户优先、网关成对、thinking 用 deep、模型键只在有覆盖时变。
 */
class AccountLlmSettingsResolverTest {

    @TempDir
    Path home;

    private AccountSettingsStore store() {
        return new AccountSettingsStore(new AccountDatabases(home.resolve("data")));
    }

    private static AccountLlmSettingsResolver resolver(AccountSettingsStore store) {
        SymbolSource symbols = SymbolSource.of(new CoercerDefault(),
            SymbolProvider.of(() -> Map.of(
                "LLM_BASE_URL", "https://global.example/v1",
                "LLM_BACKUP_URL", "https://backup.global/v1",
                "LLM_FAST_MODEL", "global-fast",
                "LLM_DEEP_MODEL", "global-deep"), 0));
        return new AccountLlmSettingsResolver(store, symbols);
    }

    @Test
    void noOverridesFallsBackToGlobal() {
        var r = resolver(store());

        LlmEndpoint fast = r.resolve("alpha", LlmTier.FAST);
        assertEquals("https://global.example/v1", fast.baseUrl());
        assertEquals("https://backup.global/v1", fast.backupUrl());
        assertEquals("global-fast", fast.model());

        LlmEndpoint thinking = r.resolve("alpha", LlmTier.THINKING);
        assertEquals("global-deep", thinking.model(), "thinking 档沿用 deep");
        assertNull(r.modelKey("alpha"), "无覆盖必须返回 null，旧缓存键不变");
    }

    @Test
    void accountModelOverridesOnlyThatTier() {
        var store = store();
        store.put("alpha", AccountSettingKeys.LLM_FAST_MODEL, "alpha-fast");
        var r = resolver(store);

        assertEquals("alpha-fast", r.resolve("alpha", LlmTier.FAST).model());
        assertEquals("global-deep", r.resolve("alpha", LlmTier.DEEP).model());
        assertEquals("global-deep", r.resolve("alpha", LlmTier.THINKING).model());
        assertEquals("global-fast", r.resolve("beta", LlmTier.FAST).model());
        assertNotNull(r.modelKey("alpha"));
        assertNull(r.modelKey("beta"));
    }

    @Test
    void baseOverrideDoesNotInheritGlobalBackup() {
        var store = store();
        store.put("alpha", AccountSettingKeys.LLM_BASE_URL, "https://acct.example/v1/");
        var r = resolver(store);

        LlmEndpoint e = r.resolve("alpha", LlmTier.FAST);
        assertEquals("https://acct.example/v1", e.baseUrl(), "账户网关去掉尾部斜杠");
        assertNull(e.backupUrl(), "换了主网关就不得沿用全局备用网关");
        assertEquals("https://acct.example/v1", r.effectiveBaseUrl("alpha"));
        assertNotNull(r.modelKey("alpha"), "换网关必须使该账户诊断缓存失效");
    }

    @Test
    void backupOnlyOverrideKeepsGlobalBase() {
        var store = store();
        store.put("alpha", AccountSettingKeys.LLM_BACKUP_URL, "https://acct-backup.example/v1");
        var r = resolver(store);

        LlmEndpoint e = r.resolve("alpha", LlmTier.FAST);
        assertEquals("https://global.example/v1", e.baseUrl());
        assertEquals("https://acct-backup.example/v1", e.backupUrl());
        assertNull(r.modelKey("alpha"), "备用网关不改变模型键");
    }

    @Test
    void explicitBackupWithAccountBaseIsKept() {
        var store = store();
        store.put("alpha", AccountSettingKeys.LLM_BASE_URL, "https://acct.example/v1");
        store.put("alpha", AccountSettingKeys.LLM_BACKUP_URL, "https://acct-backup.example/v1");
        var r = resolver(store);

        LlmEndpoint e = r.resolve("alpha", LlmTier.FAST);
        assertEquals("https://acct.example/v1", e.baseUrl());
        assertEquals("https://acct-backup.example/v1", e.backupUrl());
    }

    @Test
    void readFailureFallsBackToGlobal() {
        var r = new AccountLlmSettingsResolver(
            new com.jujin.agent.storage.setting.AccountSettingRepository() {
                @Override public java.util.Optional<String> find(String a, String k) {
                    throw new IllegalStateException("db down");
                }
                @Override public Map<String, String> findAll(String a) {
                    throw new IllegalStateException("db down");
                }
                @Override public void put(String a, String k, String v) { }
                @Override public void clear(String a, String k) { }
            },
            SymbolSource.of(new CoercerDefault(), SymbolProvider.of(() -> Map.of(
                "LLM_BASE_URL", "https://global.example/v1",
                "LLM_FAST_MODEL", "global-fast",
                "LLM_DEEP_MODEL", "global-deep"), 0)));

        assertEquals("https://global.example/v1", r.resolve("alpha", LlmTier.FAST).baseUrl());
        assertEquals("global-fast", r.resolve("alpha", LlmTier.FAST).model());
        assertNull(r.modelKey("alpha"), "读失败等同无覆盖，沿用旧缓存键");
    }
}
