package com.jujin.agent.data.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.jujin.agent.data.port.Decision;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 账户库的表结构归**迁移**管，不归 Store 管（2026-11-09）。
 *
 * <p>迁移前：三个 Store 各自 `CREATE TABLE IF NOT EXISTS`，列升级靠启动时
 * PRAGMA 自省 + `ALTER TABLE`，账户库里没有任何账本能回答"这是哪一版 schema"。
 * 现在的契约：`AccountDatabases.forAccount` 负责建库 → 跑 `db/schema/account/`
 * 迁移 → 记 `_migrations_public`，Store 只读写。
 */
class AccountSchemaMigrationTest {

    private static final String ACC = AttributionStore.DEFAULT_ACCOUNT;

    @Test
    void openingAnAccountAppliesSchemaAndRecordsLedger(@TempDir Path dir) {
        var accounts = new AccountDatabases(dir);
        var db = accounts.forAccount(ACC);

        for (String table : List.of("node_attribution", "decision_ledger", "role_verdict",
                "invalidation_kinds", "playbook_entry", "schedule", "schedule_run")) {
            assertTrue(tableExists(db, table), "账户库应有 " + table);
        }
        assertTrue(tableExists(db, PublicDatabases.MIGRATION_TABLE),
            "账户库必须登记迁移账本，否则没人知道它是哪一版 schema");
        assertEquals(1, db.query("SELECT COUNT(*) FROM " + PublicDatabases.MIGRATION_TABLE
                + " WHERE version = 'V600'").one(Integer.class).orElse(0),
            "V600 应恰好登记一次");
    }

    @Test
    void reopeningIsIdempotent(@TempDir Path dir) {
        new AccountDatabases(dir).forAccount(ACC);
        var db = new AccountDatabases(dir).forAccount(ACC);   // 第二次打开同一个库

        assertEquals(1, db.query("SELECT COUNT(*) FROM " + PublicDatabases.MIGRATION_TABLE)
            .one(Integer.class).orElse(0), "迁移不得重复登记");
    }

    /**
     * 升级路径：**已存在数据的账户库**打开后数据不动、账本补登。
     * 老库的表是旧版本建的（没有账本），迁移里的 CREATE IF NOT EXISTS 必须是 no-op。
     */
    @Test
    void existingAccountDbKeepsItsData(@TempDir Path dir) throws Exception {
        var accounts = new AccountDatabases(dir);
        var db = accounts.forAccount(ACC);
        var store = new AttributionStore(accounts);
        store.recordDecision(ACC, "diag-1",
            new Decision(java.time.LocalDate.of(2026, 1, 5), "CN",
                "600519", "value", "value", "BUY", 30, 0.8));
        accounts.close();

        // 模拟"旧库"：把账本抹掉，数据留着
        var reopened = new AccountDatabases(dir);
        var raw = reopened.forAccount(ACC);
        raw.execute("DROP TABLE " + PublicDatabases.MIGRATION_TABLE);
        assertEquals(1, raw.query("SELECT COUNT(*) FROM decision_ledger").one(Integer.class).orElse(0));

        var db2 = new AccountDatabases(dir).forAccount(ACC);
        assertEquals(1, db2.query("SELECT COUNT(*) FROM decision_ledger").one(Integer.class).orElse(0),
            "重跑迁移不得删除既有数据");
        assertEquals(1, db2.query("SELECT COUNT(*) FROM " + PublicDatabases.MIGRATION_TABLE)
            .one(Integer.class).orElse(0), "旧库应补登账本");
    }

    private static boolean tableExists(com.jujin.freeway.db.Database db, String name) {
        return db.query("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name = :n")
            .param("n", name).one(Integer.class).orElse(0) > 0;
    }
}
