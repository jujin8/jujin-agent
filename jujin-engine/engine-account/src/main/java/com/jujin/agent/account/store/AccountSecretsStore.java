package com.jujin.agent.account.store;

import com.jujin.agent.storage.secret.AccountSecretRepository;
import com.jujin.agent.storage.port.AccountDatabasePort;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 账户级密钥的持久化（`account_secret` 表）。
 *
 * <p>本地落 `accounts/&lt;id&gt;/account.db`，cloud 落共享 Postgres 的同一张表（`account_id` 即分区）——
 * 两者都通过 {@link AccountDatabasePort}，业务 SQL 一行不改。
 *
 * <p>表结构由迁移保证：本地 `db/schema/account/V609__account_secret.sql`，
 * cloud `db/schema/cloud-account/V8__account_secret.sql`。这里**不写 CREATE TABLE**。
 *
 * <p>明文存储（与 `config.json` 的现有保护级别相同）；对外只经 {@code ApiKeyStore} 回掩码。
 */
public final class AccountSecretsStore implements AccountSecretRepository {

    private final AccountDatabasePort accounts;

    @Inject
    public AccountSecretsStore(AccountDatabasePort accounts) {
        this.accounts = accounts;
    }

    /** 单键读取；未配置返回 empty（不是空串）。 */
    @Override
    public Optional<String> find(String accountId, String secretKey) {
        if (blank(accountId) || blank(secretKey)) return Optional.empty();
        return accounts.forAccount(accountId)
            .query("SELECT secret_value FROM account_secret"
                + " WHERE account_id = :a AND secret_key = :k")
            .bind("a", accountId).bind("k", secretKey)
            .one(Row.class)
            .map(r -> r.asString("secret_value"))
            .filter(v -> v != null && !v.isBlank());
    }

    /** 批量读取：只返回存在的键。 */
    @Override
    public Map<String, String> find(String accountId, Collection<String> secretKeys) {
        var out = new LinkedHashMap<String, String>();
        if (secretKeys == null) return out;
        for (String key : secretKeys) {
            find(accountId, key).ifPresent(v -> out.put(key, v));
        }
        return Map.copyOf(out);
    }

    /** 写入/覆盖。 */
    @Override
    public void put(String accountId, String secretKey, String value) {
        if (blank(accountId) || blank(secretKey)) {
            throw new IllegalArgumentException("accountId / secretKey 不得为空");
        }
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("密钥值不得为空（要删除请用 clear）");
        }
        accounts.forAccount(accountId)
            .query("INSERT INTO account_secret (account_id, secret_key, secret_value, updated_at)"
                + " VALUES (:a, :k, :v, :t)"
                + " ON CONFLICT (account_id, secret_key) DO UPDATE SET"
                + " secret_value = excluded.secret_value, updated_at = excluded.updated_at")
            .bind("a", accountId).bind("k", secretKey)
            .bind("v", value).bind("t", Instant.now().toString())
            .execute();
    }

    /** 删除（不存在也视为成功）。 */
    @Override
    public void clear(String accountId, String secretKey) {
        if (blank(accountId) || blank(secretKey)) return;
        accounts.forAccount(accountId)
            .query("DELETE FROM account_secret WHERE account_id = :a AND secret_key = :k")
            .bind("a", accountId).bind("k", secretKey)
            .execute();
    }

    private static boolean blank(String v) {
        return v == null || v.isBlank();
    }
}
