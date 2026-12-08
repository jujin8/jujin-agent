package com.jujin.agent.app.settings;

import com.jujin.agent.local.storage.db.AccountDatabases;
import com.jujin.agent.account.store.AccountSecretsStore;
import com.jujin.agent.storage.secret.AccountSecretKeys;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 解析规则：**账户自己的值优先，否则回落全局**；只有三个键允许账户覆盖。
 *
 * <p>这是"不同用户花自己的额度"的最后一道判定；判错方向就会把 A 的账单算到 B 头上。
 */
class AccountSecretResolverTest {

    @TempDir
    Path home;

    private AccountSecretsStore secrets() {
        return new AccountSecretsStore(new AccountDatabases(home.resolve("data")));
    }

    private static SymbolSource symbols(Map<String, String> values) {
        return SymbolSource.of(new CoercerDefault(), SymbolProvider.of(() -> values, 0));
    }

    @Test
    void accountValueWinsAndMissingFallsBackToGlobal() {
        var secrets = secrets();
        secrets.put("alpha", AccountSecretKeys.WEBSEARCH_API_KEY, "alpha-search-123456");
        var r = new AccountSecretResolver(secrets,
            symbols(Map.of("WEBSEARCH_API_KEY", "global-search-123456")));

        assertEquals("alpha-search-123456",
            r.lookup("alpha", AccountSecretKeys.WEBSEARCH_API_KEY));
        assertEquals("global-search-123456",
            r.lookup("beta", AccountSecretKeys.WEBSEARCH_API_KEY), "beta 没配 → 回落全局");
        assertEquals("global-search-123456", r.lookup(null, AccountSecretKeys.WEBSEARCH_API_KEY),
            "没有账户上下文 → 只看全局");
    }

    @Test
    void onlyPerAccountKeysAreOverridable() {
        var secrets = secrets();
        // 即使表里混进了非隔离键（历史数据/手工写入），解析也必须无视它
        secrets.put("alpha", "INFOWAY_API_KEY", "alpha-info-123456");
        var r = new AccountSecretResolver(secrets,
            symbols(Map.of("INFOWAY_API_KEY", "global-info-123456")));

        assertEquals("global-info-123456", r.lookup("alpha", "INFOWAY_API_KEY"));
    }

    @Test
    void noValueAnywhereReturnsNullNotBlank() {
        var r = new AccountSecretResolver(secrets(), symbols(Map.of()));
        assertNull(r.lookup("alpha", AccountSecretKeys.LLM_API_KEY));
        assertNull(r.resolve("alpha"));
    }

    @Test
    void llmCredentialSourceUsesTheLlmKey() {
        var secrets = secrets();
        secrets.put("alpha", AccountSecretKeys.LLM_API_KEY, "alpha-llm-123456");
        var r = new AccountSecretResolver(secrets,
            symbols(Map.of("LLM_API_KEY", "global-llm-123456")));

        assertEquals("alpha-llm-123456", r.resolve("alpha"));
        assertEquals("global-llm-123456", r.resolve("beta"));
    }
}
