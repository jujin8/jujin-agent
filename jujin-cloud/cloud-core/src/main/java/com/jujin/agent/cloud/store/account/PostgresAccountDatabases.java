package com.jujin.agent.cloud.store.account;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.storage.port.AccountDatabasePort;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.migration.MigrationRunner;

import java.util.Set;

/**
 * cloud 账户库适配器 —— 所有账户共享一个 Postgres Database，表内自带 account_id。
 *
 * <p>继承了 {@code AccountDatabasePort} 后，AttributionStore 的 SQL/回填/统计逻辑
 * 一行不改就能跑在 Postgres 上；本地 SQLite 仍由 {@code AccountDatabases} 承担。
 */
public final class PostgresAccountDatabases implements AccountDatabasePort {

    private final Database db;

    public PostgresAccountDatabases(CloudDatabase database) {
        this.db = database.db();
        int applied = new MigrationRunner(db, MigrationRunner.Options.defaults()
            .withPath("db/schema/cloud-account/")
            .withTable("_migrations_cloud_account")).run();
        if (applied > 0) {
            org.slf4j.LoggerFactory.getLogger(PostgresAccountDatabases.class)
                .info("[cloud] 应用 {} 个账户库迁移", applied);
        }
    }

    @Override
    public Database forAccount(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("accountId 不能为空");
        }
        return db;
    }

    @Override
    public Set<String> openedAccounts() {
        return Set.of();
    }

    @Override
    public void close() {
        // 生命周期归 CloudDatabase，不在这里关共享池
    }
}
