package com.jujin.agent.command;

import com.jujin.agent.runtime.command.CommandInvocation;
import com.jujin.agent.runtime.command.CommandOrigin;
import com.jujin.agent.runtime.command.CommandResult;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.storage.db.AccountDatabases;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 审计存储：来源/幂等键/结构化 data 必须可读回。 */
class CommandAuditStoreTest {

    @Test
    void recordsAndFindsByIdempotencyKey(@TempDir Path dir) {
        var db = new AccountDatabases(dir);
        try {
            var store = new CommandAuditStore(db);
            var ctx = AbilityContext.local("CN");
            var invocation = new CommandInvocation(ctx, "ledger_backfill",
                Map.of("today", "2026-11-13"), CommandOrigin.TUI, "key-1");
            var result = CommandResult.ok(Map.of("filled", 3), "回填完成");

            store.record("local", invocation, result);

            var found = store.find("local", "ledger_backfill", "key-1").orElseThrow();
            assertEquals(ToolStatus.OK, found.status());
            assertEquals("回填完成", found.message());
            assertEquals(3, found.data().get("filled"));
            assertTrue(store.find("local", "ledger_backfill", "other").isEmpty());
            assertTrue(store.find("other", "ledger_backfill", "key-1").isEmpty());

            var recent = store.recent("local", 10);
            assertEquals(1, recent.size());
            assertEquals("TUI", recent.get(0).origin());
            assertEquals("key-1", recent.get(0).idempotencyKey());
        } finally {
            db.close();
        }
    }
}
