package com.jujin.agent.local.http.settings;

import com.jujin.agent.local.http.settings.ApiKeyStore;

import com.jujin.agent.local.storage.db.AccountDatabases;
import com.jujin.agent.account.store.AccountSecretsStore;
import com.jujin.agent.account.store.AccountSettingsStore;
import com.jujin.agent.storage.secret.AccountSecretKeys;
import com.jujin.agent.storage.setting.AccountSettingKeys;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 密钥读写的三条硬约束：**不回传明文、来源按优先级、只改白名单键**。
 */
class ApiKeyStoreTest {

    @TempDir
    Path homeDir;

    private Path config() { return homeDir.resolve("config.json"); }

    private ApiKeyStore store(Map<String, String> sysprops, Map<String, String> env) {
        return new ApiKeyStore(config(), sysprops::get, env::get, k -> null);
    }

    private AccountSecretsStore secrets() {
        return new AccountSecretsStore(new AccountDatabases(homeDir.resolve("data")));
    }

    private AccountSettingsStore settings() {
        return new AccountSettingsStore(new AccountDatabases(homeDir.resolve("data")));
    }

    private ApiKeyStore accountStore(AccountSecretsStore secrets, boolean cloud) {
        return new ApiKeyStore(config(), k -> null, k -> null, k -> null, secrets, settings(), cloud);
    }

    private static ApiKeyStore.Field field(ApiKeyStore.Snapshot s, String scope, String key) {
        return s.fields().stream().filter(f -> f.scope().equals(scope) && f.key().equals(key))
            .findFirst().orElseThrow();
    }

    @Test
    void reportsSourceAndNeverReturnsPlaintext() throws Exception {
        Files.writeString(config(), """
            {"LLM_API_KEY":"sk-1234567890abcd","OTHER":"keep-me"}
            """);
        var store = store(Map.of(), Map.of());

        var llm = store.status().fields().stream()
            .filter(f -> f.key().equals("LLM_API_KEY")).findFirst().orElseThrow();

        assertTrue(llm.configured());
        assertEquals("config.json", llm.source());
        assertEquals("sk-1…abcd", llm.masked());
        assertFalse(llm.masked().contains("1234567890"), "掩码不能泄露中间段");
        assertFalse(store.status().toString().contains("sk-1234567890abcd"),
            "状态对象里不允许出现完整密钥");
    }

    @Test
    void syspropAndEnvWinOverFileInReportedSource() throws Exception {
        Files.writeString(config(), """
            {"WEBSEARCH_API_KEY":"file-key-12345678"}
            """);

        var fromEnv = store(Map.of(), Map.of("WEBSEARCH_API_KEY", "env-key-12345678"))
            .status().fields().stream().filter(f -> f.key().equals("WEBSEARCH_API_KEY"))
            .findFirst().orElseThrow();
        assertEquals("环境变量", fromEnv.source());

        var fromSys = store(Map.of("WEBSEARCH_API_KEY", "sys-key-12345678"), Map.of())
            .status().fields().stream().filter(f -> f.key().equals("WEBSEARCH_API_KEY"))
            .findFirst().orElseThrow();
        assertEquals("系统属性（-D）", fromSys.source());
    }

    @Test
    void saveOnlyTouchesWhitelistedKeysAndPreservesTheRest() throws Exception {
        Files.writeString(config(), """
            {"LLM_API_KEY":"old","OTHER":"keep-me","diagnosis":{"debateRounds":3}}
            """);
        var store = store(Map.of(), Map.of());

        store.save(Map.of("WEBSEARCH_API_KEY", "search-key-123456"), List.of("LLM_API_KEY"));

        var json = JsonUtils.parseObject(Files.readString(config())).toMap();
        assertEquals("search-key-123456", json.get("WEBSEARCH_API_KEY"));
        assertEquals("keep-me", json.get("OTHER"));
        assertTrue(json.containsKey("diagnosis"), "嵌套配置必须保留");
        assertFalse(json.containsKey("LLM_API_KEY"), "clear 必须删掉该键");
    }

    @Test
    void blankValueMeansKeepAndUnknownKeyIsRejected() {
        var store = store(Map.of(), Map.of());
        var before = store.status();

        var after = store.save(Map.of("LLM_API_KEY", "   "), List.of());
        assertFalse(after.fields().stream().anyMatch(f -> f.key().equals("LLM_API_KEY")
            && f.configured()), "空串不能写入");

        assertThrows(IllegalArgumentException.class,
            () -> store.save(Map.of("freedom.http.server.port", "9999"), List.of()));
        assertThrows(IllegalArgumentException.class,
            () -> store.save(Map.of(), List.of("SOME_OTHER_KEY")));
        assertEquals(before.fields().size(), after.fields().size());
    }

    @Test
    void corruptConfigIsNeverOverwritten() throws Exception {
        Files.writeString(config(), "{not json");
        var store = store(Map.of(), Map.of());

        assertThrows(IllegalStateException.class,
            () -> store.save(Map.of("LLM_API_KEY", "new-key-123456"), List.of()));
        assertEquals("{not json", Files.readString(config()), "解析失败时不能落盘");
    }

    @Test
    void maskIsSafeForShortOrMissingValues() {
        assertEquals("", ApiKeyStore.mask(null));
        assertEquals("已设置", ApiKeyStore.mask("short"));
        assertEquals("abcd…wxyz", ApiKeyStore.mask("abcdefghijklmnopwxyz"));
    }

    // ── 双作用域 ────────────────────────────────────────────

    @Test
    void accountRowsAreTheThreeSecretsPlusFourLlmSettingsAndFallBackToGlobal() throws Exception {
        Files.writeString(config(), """
            {"LLM_API_KEY":"global-llm-123456","INFOWAY_API_KEY":"global-info-123456"}
            """);
        var store = accountStore(secrets(), false);

        var globalLlm = field(store.status("alpha"), "global", "LLM_API_KEY");
        var accountLlm = field(store.status("alpha"), "account", "LLM_API_KEY");

        assertTrue(globalLlm.configured());
        assertEquals("global", globalLlm.scope());
        assertFalse(globalLlm.immediate(), "global 行保存后仍需重启");
        assertFalse(accountLlm.configured());
        assertEquals("未设置（使用全局）", accountLlm.source());
        assertTrue(accountLlm.immediate(), "账户行保存后立即生效");
        assertEquals(17, store.status("alpha").fields().size(),
            "10 个 global + 7 个 account（3 密钥 + 4 LLM 配置）");
        assertTrue(store.status("alpha").fields().stream()
            .noneMatch(f -> f.scope().equals("account") && f.key().equals("INFOWAY_API_KEY")));

        var globalBase = field(store.status("alpha"), "global", "LLM_BASE_URL");
        assertFalse(globalBase.secret());
        assertFalse(globalBase.configured());
        assertEquals("", globalBase.value(), "未配置的非密钥字段 value 为空");
        assertEquals("", globalBase.masked(), "非密钥字段不做掩码");

        var secret = field(store.status("alpha"), "global", "LLM_API_KEY");
        assertTrue(secret.secret());
        assertEquals("", secret.value(), "密钥 value 永远为空");
        assertFalse(secret.masked().isEmpty());
    }

    @Test
    void accountSaveIsIsolatedAndDoesNotTouchConfigFile() throws Exception {
        Files.writeString(config(), """
            {"LLM_API_KEY":"global-llm-123456"}
            """);
        String before = Files.readString(config());
        var secrets = secrets();
        var store = accountStore(secrets, false);

        store.save("alpha", "account",
            Map.of("LLM_API_KEY", "alpha-llm-123456"), List.of());

        assertEquals("alpha-llm-123456",
            secrets.find("alpha", AccountSecretKeys.LLM_API_KEY).orElseThrow());
        assertTrue(secrets.find("beta", AccountSecretKeys.LLM_API_KEY).isEmpty());
        assertEquals(before, Files.readString(config()), "账户保存不能改全局 config.json");

        var alpha = field(store.status("alpha"), "account", "LLM_API_KEY");
        assertTrue(alpha.configured());
        assertEquals("当前账户", alpha.source());
        assertEquals("alph…3456", alpha.masked());
        assertFalse(field(store.status("beta"), "account", "LLM_API_KEY").configured(),
            "另一个账户必须看不到 alpha 的 key");
    }

    @Test
    void clearingAccountKeyRestoresGlobalFallback() {
        var secrets = secrets();
        var store = accountStore(secrets, false);
        store.save("alpha", "account", Map.of("WEBSEARCH_API_KEY", "alpha-search-123456"),
            List.of());

        store.save("alpha", "account", Map.of(), List.of("WEBSEARCH_API_KEY"));

        assertTrue(secrets.find("alpha", AccountSecretKeys.WEBSEARCH_API_KEY).isEmpty());
        assertEquals("未设置（使用全局）",
            field(store.status("alpha"), "account", "WEBSEARCH_API_KEY").source());
    }

    @Test
    void accountScopeRejectsGlobalOnlyKeys() {
        var store = accountStore(secrets(), false);
        assertThrows(IllegalArgumentException.class,
            () -> store.save("alpha", "account", Map.of("INFOWAY_API_KEY", "x"), List.of()));
        assertThrows(IllegalArgumentException.class,
            () -> store.save("alpha", "account", Map.of(), List.of("NOTIFY_WEBHOOK_URL")));
    }

    @Test
    void cloudRejectsGlobalWritesButAllowsAccountWrites() {
        var store = accountStore(secrets(), true);
        assertTrue(store.isCloud());
        assertThrows(ApiKeyStore.GlobalWriteRejectedException.class,
            () -> store.save("alpha", "global", Map.of("LLM_API_KEY", "x"), List.of()));

        assertDoesNotThrow(() -> store.save("alpha", "account",
            Map.of("LLM_API_KEY", "alpha-llm-123456"), List.of()));
    }

    @Test
    void missingAccountContextCannotWriteAccountKeys() {
        var store = accountStore(secrets(), false);
        assertThrows(IllegalArgumentException.class,
            () -> store.save(null, "account", Map.of("LLM_API_KEY", "x"), List.of()));
        assertThrows(IllegalArgumentException.class,
            () -> store.save("  ", "account", Map.of("LLM_API_KEY", "x"), List.of()));
    }

    @Test
    void accountLlmSettingsAreIsolatedAndReturnedInPlaintext() throws Exception {
        Files.writeString(config(), """
            {"LLM_FAST_MODEL":"global-fast"}
            """);
        String before = Files.readString(config());
        var store = accountStore(secrets(), false);

        store.save("alpha", "account", Map.of(
            "LLM_FAST_MODEL", "alpha-fast",
            "LLM_BASE_URL", "https://alpha.example/v1/"), List.of());

        var fast = field(store.status("alpha"), "account", "LLM_FAST_MODEL");
        assertTrue(fast.configured());
        assertFalse(fast.secret());
        assertEquals("alpha-fast", fast.value());
        assertEquals("", fast.masked());
        assertEquals("当前账户", fast.source());

        var base = field(store.status("alpha"), "account", "LLM_BASE_URL");
        assertEquals("https://alpha.example/v1", base.value(), "保存时去掉尾部斜杠");
        assertFalse(field(store.status("beta"), "account", "LLM_FAST_MODEL").configured());
        assertEquals(before, Files.readString(config()), "账户配置不能改全局 config.json");

        store.save("alpha", "account", Map.of(), List.of("LLM_FAST_MODEL"));
        assertEquals("未设置（使用全局）",
            field(store.status("alpha"), "account", "LLM_FAST_MODEL").source());
    }

    @Test
    void badGatewayIsRejectedBeforeAnyWrite() {
        var store = accountStore(secrets(), false);
        assertThrows(IllegalArgumentException.class,
            () -> store.save("alpha", "account",
                Map.of("LLM_BASE_URL", "ftp://gw.example/v1"), List.of()));
        assertThrows(IllegalArgumentException.class,
            () -> store.save("alpha", "account",
                Map.of("LLM_BASE_URL", "https://user:pass@gw.example/v1"), List.of()));
        assertThrows(IllegalArgumentException.class,
            () -> store.save(Map.of("LLM_BASE_URL", "not-a-url"), List.of()));
    }
}
