package com.jujin.agent.account.store;

import com.jujin.agent.storage.setting.AccountSettingRepository;
import com.jujin.agent.storage.port.AccountDatabasePort;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 账户级非密钥配置（`account_setting` 表）。
 *
 * <p>本地落 `accounts/&lt;id&gt;/account.db`，cloud 落共享 Postgres 的同一张表（`account_id` 即分区）——
 * 都通过 {@link AccountDatabasePort}，业务 SQL 一行不改。表结构由迁移保证：
 * 本地 `db/schema/account/V610__account_setting.sql`，cloud `db/schema/cloud-account/V9__...`。
 *
 * <p>明文存储；这些值不是密钥，读取接口直接回传用于编辑。
 */
public final class AccountSettingsStore implements AccountSettingRepository {

    private final AccountDatabasePort accounts;

    @Inject
    public AccountSettingsStore(AccountDatabasePort accounts) {
        this.accounts = accounts;
    }

    @Override
    public Optional<String> find(String accountId, String settingKey) {
        if (blank(accountId) || blank(settingKey)) return Optional.empty();
        return accounts.forAccount(accountId)
            .query("SELECT setting_value FROM account_setting"
                + " WHERE account_id = :a AND setting_key = :k")
            .bind("a", accountId).bind("k", settingKey)
            .one(Row.class)
            .map(r -> r.asString("setting_value"))
            .filter(v -> v != null && !v.isBlank());
    }

    @Override
    public Map<String, String> findAll(String accountId) {
        var out = new LinkedHashMap<String, String>();
        if (blank(accountId)) return Map.of();
        var rows = accounts.forAccount(accountId)
            .query("SELECT setting_key, setting_value FROM account_setting WHERE account_id = :a")
            .bind("a", accountId)
            .list(Row.class);
        for (Row row : rows) {
            String key = row.asString("setting_key");
            String value = row.asString("setting_value");
            if (key != null && value != null && !value.isBlank()) out.put(key, value);
        }
        return Map.copyOf(out);
    }

    @Override
    public void put(String accountId, String settingKey, String value) {
        if (blank(accountId) || blank(settingKey)) {
            throw new IllegalArgumentException("accountId / settingKey 不得为空");
        }
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("配置值不得为空（要删除请用 clear）");
        }
        accounts.forAccount(accountId)
            .query("INSERT INTO account_setting (account_id, setting_key, setting_value, updated_at)"
                + " VALUES (:a, :k, :v, :t)"
                + " ON CONFLICT (account_id, setting_key) DO UPDATE SET"
                + " setting_value = excluded.setting_value, updated_at = excluded.updated_at")
            .bind("a", accountId).bind("k", settingKey)
            .bind("v", value).bind("t", Instant.now().toString())
            .execute();
    }

    @Override
    public void clear(String accountId, String settingKey) {
        if (blank(accountId) || blank(settingKey)) return;
        accounts.forAccount(accountId)
            .query("DELETE FROM account_setting WHERE account_id = :a AND setting_key = :k")
            .bind("a", accountId).bind("k", settingKey)
            .execute();
    }

    private static boolean blank(String v) {
        return v == null || v.isBlank();
    }
}
