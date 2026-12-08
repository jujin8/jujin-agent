package com.jujin.agent.local.http.handler;

import com.jujin.agent.http.handlers.analysis.*;
import com.jujin.agent.http.handlers.market.*;
import com.jujin.agent.http.handlers.metrics.*;
import com.jujin.agent.http.handlers.content.*;
import com.jujin.agent.http.handlers.profile.*;
import com.jujin.agent.http.handlers.ledger.*;
import com.jujin.agent.http.handlers.runtime.*;
import com.jujin.agent.local.http.handler.*;

import com.jujin.agent.local.http.settings.ApiKeyStore;
import com.jujin.agent.local.http.handler.SettingsHandlers;

import com.jujin.agent.local.http.setup.SetupVerificationCache;
import com.jujin.agent.llm.LlmClient;
import com.jujin.agent.llm.LlmHealth;
import com.jujin.agent.llm.LlmHealthProbe;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.local.storage.db.AccountDatabases;
import com.jujin.agent.account.store.AccountSecretsStore;
import com.jujin.agent.account.store.AccountSettingsStore;
import com.jujin.agent.storage.secret.AccountSecretKeys;
import com.jujin.agent.storage.setting.AccountSettingKeys;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 设置页写密钥的入参形状：`bodyAsJson(Map.class)` 只保证外层是 Map，
 * 嵌套对象/数组仍是 JsonObject/JsonArray —— 曾经把 `{"values":{...}}` 误判成"不是对象"。
 */
class SettingsHandlersTest {

    @TempDir
    Path homeDir;

    private static final class FakeCtx {
        Object body;
        int status;
        String json;

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "bodyAsJson" -> body;
                    case "sendJson" -> {
                        status = ((Number) a[0]).intValue();
                        json = JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "pathVar" -> Optional.empty();
                    case "queryParam" -> Optional.empty();
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }

    private ApiKeyStore store(Path config) {
        return new ApiKeyStore(config, k -> null, k -> null, k -> null);
    }

    private ApiKeyStore accountStore(Path config, AccountSecretsStore secrets) {
        return new ApiKeyStore(config, k -> null, k -> null, k -> null, secrets,
            new AccountSettingsStore(new AccountDatabases(homeDir.resolve("data"))), false);
    }

    private static void runAs(String account, SettingsHandlers.SaveKeys handler, FakeCtx ctx) {
        try {
            RequestContext.run(RequestAccount.local(account), () -> {
                try {
                    handler.handle(ctx.proxy());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void savesValuesNestedAsJsonObject() throws Exception {
        Path config = homeDir.resolve("config.json");
        var ctx = new FakeCtx();
        ctx.body = Map.of("values",
            JsonUtils.parseObject("{\"LLM_API_KEY\":\"secret-key-123456\"}"));

        new SettingsHandlers.SaveKeys(store(config)).handle(ctx.proxy());

        assertEquals(200, ctx.status, ctx.json);
        assertTrue(Files.readString(config).contains("\"LLM_API_KEY\": \"secret-key-123456\""),
            "值必须落到 config.json");
        assertFalse(ctx.json.contains("secret-key-123456"), "响应不能回传明文：" + ctx.json);
        assertTrue(ctx.json.contains("\"configured\":true"), ctx.json);
    }

    @Test
    void rejectsUnknownKeysWithoutWriting() throws Exception {
        Path config = homeDir.resolve("config.json");
        var ctx = new FakeCtx();
        ctx.body = Map.of("values", JsonUtils.parseObject("{\"FOO\":\"x\"}"));

        new SettingsHandlers.SaveKeys(store(config)).handle(ctx.proxy());

        assertEquals(400, ctx.status, ctx.json);
        assertFalse(Files.exists(config), "校验失败不落盘");
    }

    @Test
    void accountScopeWritesOnlyThatAccountsStoreAndStaysMasked() {
        Path config = homeDir.resolve("config.json");
        var secrets = new AccountSecretsStore(new AccountDatabases(homeDir.resolve("data")));
        var ctx = new FakeCtx();
        ctx.body = Map.of("scope", "account",
            "values", Map.of("LLM_API_KEY", "alpha-secret-123456"));

        runAs("alpha", new SettingsHandlers.SaveKeys(accountStore(config, secrets)), ctx);

        assertEquals(200, ctx.status, ctx.json);
        assertEquals("alpha-secret-123456",
            secrets.find("alpha", AccountSecretKeys.LLM_API_KEY).orElseThrow());
        assertTrue(secrets.find("beta", AccountSecretKeys.LLM_API_KEY).isEmpty());
        assertFalse(Files.exists(config), "account 作用域不写 config.json");
        assertFalse(ctx.json.contains("alpha-secret-123456"), "响应不能回传明文：" + ctx.json);
        assertTrue(ctx.json.contains("\"scope\":\"account\""), ctx.json);
        assertTrue(ctx.json.contains("\"accountId\":\"alpha\""), ctx.json);
    }

    @Test
    void accountScopeWithoutRequestContextIsRejected() throws Exception {
        var ctx = new FakeCtx();
        ctx.body = Map.of("scope", "account", "values", Map.of("LLM_API_KEY", "x"));

        new SettingsHandlers.SaveKeys(store(homeDir.resolve("config.json"))).handle(ctx.proxy());

        assertEquals(400, ctx.status, ctx.json);
        assertTrue(ctx.json.contains("账户"), ctx.json);
    }

    @Test
    void globalScopeInCloudReturns409() throws Exception {
        var ctx = new FakeCtx();
        ctx.body = Map.of("scope", "global", "values", Map.of("LLM_API_KEY", "x"));
        var secrets = new AccountSecretsStore(new AccountDatabases(homeDir.resolve("data")));
        var cloud = new ApiKeyStore(homeDir.resolve("config.json"), k -> null, k -> null, k -> null,
            secrets, true);

        new SettingsHandlers.SaveKeys(cloud).handle(ctx.proxy());

        assertEquals(409, ctx.status, ctx.json);
        assertTrue(ctx.json.contains("云部署"), ctx.json);
    }

    @Test
    void accountScopeCanSaveLlmModelAndReturnsPlaintextValue() {
        Path config = homeDir.resolve("config.json");
        var settings = new AccountSettingsStore(new AccountDatabases(homeDir.resolve("data")));
        var ctx = new FakeCtx();
        ctx.body = Map.of("scope", "account",
            "values", Map.of("LLM_FAST_MODEL", "alpha-fast",
                "LLM_BASE_URL", "https://alpha.example/v1"));

        runAs("alpha", new SettingsHandlers.SaveKeys(
            new ApiKeyStore(config, k -> null, k -> null, k -> null,
                new AccountSecretsStore(new AccountDatabases(homeDir.resolve("data"))),
                settings, false)), ctx);

        assertEquals(200, ctx.status, ctx.json);
        assertEquals("alpha-fast",
            settings.find("alpha", AccountSettingKeys.LLM_FAST_MODEL).orElseThrow());
        assertEquals("https://alpha.example/v1",
            settings.find("alpha", AccountSettingKeys.LLM_BASE_URL).orElseThrow());
        assertFalse(Files.exists(config), "account 作用域不写 config.json");
        assertTrue(ctx.json.contains("\"value\":\"alpha-fast\""), ctx.json);
        assertTrue(ctx.json.contains("\"secret\":false"), ctx.json);
    }

    @Test
    void accountSaveInvalidatesHealthAndOldVerificationDoesNotMatchNewKey() {
        Path config = homeDir.resolve("config.json");
        var databases = new AccountDatabases(homeDir.resolve("data"));
        var store = new ApiKeyStore(config, k -> null, k -> null, k -> null,
            new AccountSecretsStore(databases), new AccountSettingsStore(databases), false);
        LlmClient client = (LlmClient) java.lang.reflect.Proxy.newProxyInstance(
            LlmClient.class.getClassLoader(), new Class<?>[]{LlmClient.class},
            (p, m, a) -> switch (m.getName()) {
                case "health" -> new LlmHealth(LlmHealth.Status.READY, 200, 1, "ok");
                case "modelId" -> "m";
                case "providerId" -> "https://gw.example/v1";
                case "toString" -> "FakeLlm";
                case "hashCode" -> System.identityHashCode(p);
                case "equals" -> p == a[0];
                default -> null;
            });
        var probe = new LlmHealthProbe(client);
        var verification = new SetupVerificationCache();
        probe.check("alpha");
        assertEquals(LlmHealth.Status.READY, probe.peek("alpha").status());
        verification.record("alpha", "https://gw.example/v1", "f", "d", "old", "fast");

        var ctx = new FakeCtx();
        ctx.body = Map.of("scope", "account",
            "values", Map.of("LLM_API_KEY", "new-key-123456"));
        runAs("alpha", new SettingsHandlers.SaveKeys(store, probe), ctx);

        assertEquals(200, ctx.status, ctx.json);
        assertNull(probe.peek("alpha"), "保存账户 LLM 配置后旧 health 必须失效");
        assertTrue(verification.verified("alpha", "https://gw.example/v1", "f", "d", "new-key-123456")
            .isEmpty(), "旧 key 的验证结果不能匹配新 key");
    }
}
