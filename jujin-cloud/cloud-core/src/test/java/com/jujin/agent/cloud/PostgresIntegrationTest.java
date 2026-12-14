package com.jujin.agent.cloud;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.account.PostgresAccountDatabases;
import com.jujin.agent.cloud.store.scheduler.PostgresScheduleStore;
import com.jujin.agent.cloud.store.job.PostgresRunStore;
import com.jujin.agent.cloud.store.job.PostgresJobStore;
import com.jujin.agent.cloud.store.account.PostgresWatchlistStore;
import com.jujin.agent.cloud.store.session.PostgresSessionStore;
import com.jujin.agent.cloud.store.session.PostgresTurnLeaseStore;
import com.jujin.agent.cloud.store.session.PostgresApprovalGrantStore;
import com.jujin.agent.cloud.store.session.PostgresTurnQueueBackend;
import com.jujin.agent.cloud.store.session.PostgresAsyncRunningStore;
import com.jujin.agent.cloud.store.session.PostgresSteerMailboxBackend;
import com.jujin.agent.harness.loop.TurnQueue;
import com.jujin.agent.harness.loop.SteerMailbox;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.scheduler.ScheduleStore;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import com.jujin.agent.cloud.store.account.PostgresMemoryRepository;
import com.jujin.agent.cloud.store.account.PostgresPortfolioRepository;
import com.jujin.agent.storage.port.Decision;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 PostgreSQL 集成测试：默认直连本机 jujin8；可用环境变量覆盖。
 *
 * <p>cloud/DB 相关验证不再使用 H2。
 */
class PostgresIntegrationTest {

    private CloudDatabase database;

    @AfterEach
    void cleanup() {
        if (database != null) database.close();
        PostgresTestSupport.clear();
    }

    private CloudDatabase db() {
        PostgresTestSupport.configure();
        database = new CloudDatabase(
            SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties()));
        return database;
    }

    @Test
    void attributionUpsertIsIdempotentOnPostgres() {
        var ledger = new AttributionStore(new PostgresAccountDatabases(db()));
        String account = "it-" + System.nanoTime();
        var id = "CN:600519:value:2026-11-12";
        ledger.recordDecision(account, id, new Decision(
            LocalDate.of(2026, 11, 12), "CN", "600519", "value", "value",
            "BUY", 50, 0.8));
        // 同一个 diagnosisId 再写一次：Postgres ON CONFLICT 必须覆盖而不是新增
        ledger.recordDecision(account, id, new Decision(
            LocalDate.of(2026, 11, 12), "CN", "600519", "value", "value",
            "HOLD", 20, 0.6));

        assertEquals(1, ledger.decisionCount(account), "幂等 upsert 只能留一行");
        var recent = ledger.recentDecisions(account, "value", "diagnosis", 10);
        assertEquals("HOLD", recent.get(0).decision(), "第二次写入必须覆盖");
    }

    /**
     * 账户隔离：共享 Postgres 上 backfilledCount 必须只数本账户。
     *
     * <p>旧实现 `WHERE backfilled_at IS NOT NULL` 没有 account_id；local 每账户独立库
     * 才不会暴露，cloud 共享库会把其他账户的回填数算进来（审计 P1-e1）。
     */
    @Test
    void backfilledCountIsScopedToAccountOnSharedPostgres() {
        var ledger = new AttributionStore(new PostgresAccountDatabases(db()));
        String a = "it-a-" + System.nanoTime();
        String b = "it-b-" + System.nanoTime();
        var decision = new Decision(LocalDate.of(2026, 11, 12), "CN", "600519",
            "value", "value", "BUY", 50, 0.8);
        ledger.recordDecision(a, "CN:600519:value:2026-11-12", decision);
        ledger.recordDecision(b, "CN:600519:value:2026-11-12", decision);

        ledger.backfillDecision(a, "CN:600519:value:2026-11-12", 5, 0.012, 0.003, null);

        assertEquals(1, ledger.backfilledCount(a), "本账户已回填 1 条");
        assertEquals(0, ledger.backfilledCount(b), "不得把 A 的回填数算进 B");
    }

    /**
     * 审计行的完成/接管更新必须带 account_id：共享 Postgres 上不能靠 id 改别人的行。
     */
    @Test
    void commandAuditUpdatesAreScopedToAccountOnSharedPostgres() {
        var accounts = new PostgresAccountDatabases(db());
        var store = new com.jujin.agent.command.CommandAuditStore(accounts);
        String a = "it-a-" + System.nanoTime();
        String b = "it-b-" + System.nanoTime();
        String rowId = java.util.UUID.randomUUID().toString();
        String now = Instant.now().toString();
        accounts.forAccount(a).query("INSERT INTO command_audit (id, account_id, command_id,"
                + " origin, idempotency_key, status, message, detail, data_json, tool_text,"
                + " succeeded, failed, created_at) VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, NULL,"
                + " NULL, 0, 0, ?)", rowId, a, "cmd_a", "WEB", "key-a", "RUNNING", now)
            .execute();

        // 另一个账户拿着同一个行 id 调 complete：不能改到 A 的行。
        store.complete(b, rowId, com.jujin.agent.runtime.command.CommandResult.ok(
            Map.of(), "hijack"));

        assertEquals("RUNNING", accounts.forAccount(a)
                .query("SELECT status FROM command_audit WHERE account_id = ? AND id = ?", a, rowId)
                .one(String.class).orElse(null), "跨账户 complete 必须命中 0 行");
        assertEquals(0L, accounts.forAccount(b)
                .query("SELECT COUNT(*) FROM command_audit WHERE account_id = ?", b)
                .one(Long.class).orElse(0L));
    }

    @Test
    void concurrentSessionWritesGetUniqueSeqOnPostgres() throws Exception {
        var database = db();
        var a = new PostgresSessionStore(database);
        // 真正的多副本 = 独立 Database/连接池；同一个 Database 实例禁止并发事务。
        var secondary = new CloudDatabase(
            SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties()));
        var b = new PostgresSessionStore(secondary);
        String account = "it-" + System.nanoTime();
        int n = 20;
        var seqs = java.util.concurrent.ConcurrentHashMap.<Long>newKeySet();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            var tasks = new java.util.ArrayList<java.util.concurrent.Callable<Void>>();
            for (int i = 0; i < n; i++) {
                final int idx = i;
                tasks.add(() -> {
                    var store = idx % 2 == 0 ? a : b;
                    long seq = store.nextSeq(account, "s-concurrent");
                    seqs.add(seq);
                    store.append(account, "s-concurrent", new com.jujin.agent.runtime.event.EventProtocol.Envelope(
                        com.jujin.agent.runtime.event.EventProtocol.VERSION, seq,
                        "turn_started", System.currentTimeMillis(), java.util.Map.of("turn", idx)));
                    return null;
                });
            }
            var futures = pool.invokeAll(tasks);
            for (var f : futures) f.get(); // 不吞掉并发 append 的异常
        } finally {
            pool.shutdownNow();
            secondary.close();
        }
        assertEquals(n, seqs.size(), "跨副本分配的 seq 必须互不重复");
        assertEquals(n, a.events(account, "s-concurrent").size(), "每个事件都必须落表，不能互相覆盖");
    }

    @Test
    void sessionMonthlyPartitionsArchiveOnPostgres() {
        var store = new PostgresSessionStore(db());
        long oldAt = java.time.LocalDate.of(2020, 1, 15).atStartOfDay(java.time.ZoneOffset.UTC)
            .toInstant().toEpochMilli();
        long seq = store.nextSeq("it-parts", "old");
        store.append("it-parts", "old", new com.jujin.agent.runtime.event.EventProtocol.Envelope(
            com.jujin.agent.runtime.event.EventProtocol.VERSION, seq, "turn_started", oldAt,
            java.util.Map.of("turn", 1)));
        assertTrue(store.archiveOldPartitions(1) >= 1);
        assertTrue(store.events("it-parts", "old").isEmpty());
    }

    @Test
    void archiveLeaderLeaseIsExclusiveOnPostgres() throws Exception {
        var store = new PostgresSessionStore(db());
        assertTrue(store.acquireArchiveLease("replica-A", 60_000L));
        assertFalse(store.acquireArchiveLease("replica-B", 60_000L));
        assertTrue(store.renewArchiveLease("replica-A", 60_000L));
        assertFalse(store.acquireArchiveLease("replica-B", 60_000L));
        store.releaseArchiveLease("replica-A");
        assertTrue(store.acquireArchiveLease("replica-B", 500L));
        assertFalse(store.acquireArchiveLease("replica-A", 60_000L));
        Thread.sleep(600);
        assertTrue(store.acquireArchiveLease("replica-A", 60_000L));
    }

    @Test
    void turnLeaseAndApprovalsAreSharedOnPostgres() {
        var db = db();
        var key = SessionKey.of("it-lease", "s");
        var leases = new PostgresTurnLeaseStore(db);
        assertTrue(leases.tryStart(key, 1L));
        assertFalse(leases.tryStart(key, 2L));
        leases.heartbeat(key, 1L);
        assertTrue(leases.cancel(key));
        assertTrue(leases.isCancelled(key));
        leases.finish(key, 1L);
        assertFalse(leases.isRunning(key));

        var grants = new PostgresApprovalGrantStore(db);
        grants.grant(key, "save_report");
        assertTrue(grants.isGranted(key, "save_report"));
        grants.revoke(key, "save_report");
        assertFalse(grants.isGranted(key, "save_report"));
    }

    @Test
    void turnQueueAndSteerMailboxCrossReplicaOnPostgres() {
        var db = db();
        var key = SessionKey.of("it-queue", "s");
        var replicaA = new TurnQueue(new PostgresTurnQueueBackend(db));
        var replicaB = new TurnQueue(new PostgresTurnQueueBackend(db));
        var item = new TurnQueue.Item("it-queue", "s", "排队", false);
        assertEquals(1, replicaA.offer(item));
        assertEquals(1, replicaB.size(key), "另一个副本应看到队列");
        assertEquals("排队", replicaB.poll(key).message());
        assertEquals(0, replicaA.size(key));

        var steerA = new SteerMailbox(new PostgresSteerMailboxBackend(db));
        var steerB = new SteerMailbox(new PostgresSteerMailboxBackend(db));
        var note = steerA.offer(key, "补充");
        assertNotNull(note);
        assertEquals(1, steerB.size(key));
        assertEquals(note.id(), steerB.drain(key).get(0).id());
    }

    @Test
    void asyncRunningAndQueueLimitAreSharedOnPostgres() {
        var db = db();
        String account = "it-async-" + System.nanoTime();
        var key = SessionKey.of(account, "s");
        var running = new PostgresAsyncRunningStore(db);
        assertTrue(running.add(key));
        assertFalse(running.add(key));
        assertTrue(running.touch(key));
        running.remove(key);

        var queue = new TurnQueue(new PostgresTurnQueueBackend(db));
        for (int i = 0; i < TurnQueue.MAX_PER_SESSION; i++) {
            assertTrue(queue.offer(new TurnQueue.Item(account, "s", "m" + i, false)) > 0);
        }
        assertEquals(-1, queue.offer(new TurnQueue.Item(account, "s", "overflow", false)));
    }

    @Test
    void scheduleLeaseClaimIsExclusiveOnPostgres() throws Exception {
        var store = new PostgresScheduleStore(db());
        String account = "it-" + System.nanoTime();
        store.create(account, "s1", "集成测试", "分析 600519", "0 9 * * 1-5", 1000L);

        assertTrue(store.claimDue(account, "s1", 1000L, "replica-A", 60_000L));
        assertFalse(store.claimDue(account, "s1", 0L, "replica-B", 60_000L),
            "active lease 必须阻止第二个副本");
        assertFalse(store.claimDue(account, "s1", 0L, "replica-A", 60_000L),
            "同一副本也不能在 active lease 下重复认领");

        // 另建一条短租约任务验证过期回收
        store.create(account, "s2", "短租约", "分析 600519", "0 9 * * 1-5", 2000L);
        assertTrue(store.claimDue(account, "s2", 2000L, "replica-A", 1L));
        Thread.sleep(10);
        assertEquals(1, store.reclaimExpiredLeases(account, System.currentTimeMillis()));
        var s2 = store.get(account, "s2");
        assertTrue(s2.nextFireAt() > 0);
        assertTrue(store.claimDue(account, "s2", s2.nextFireAt(), "replica-B", 60_000L));
    }

    @Test
    void runStoreIsSharedAcrossReplicas() {
        var db = db();
        var a = new PostgresRunStore(db);
        var secondary = new CloudDatabase(
            SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties()));
        try {
            var b = new PostgresRunStore(secondary);
            var run = a.create("diagnosis.full", "it-run", "跨副本 run");

            assertTrue(b.get(run.id()).isPresent(), "B 必须能看到 A 提交的 run");
            assertTrue(b.cancel(run.id(), "B 取消"), "B 必须能取消 A 提交的 run");
            assertEquals("CANCELLED", a.get(run.id()).orElseThrow().status().name(),
                "A 必须看到 B 的取消结果");
        } finally {
            secondary.close();
        }
    }

    @Test
    void jobStoreIsSharedAcrossReplicas() {
        var db = db();
        var a = new PostgresJobStore(db);
        var secondary = new CloudDatabase(
            SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties()));
        try {
            var b = new PostgresJobStore(secondary);
            String id = "it-job-" + System.nanoTime();
            a.save(new JobStore.Job(id, "backtest", JobStore.RUNNING, 10, "day 1",
                Map.of("strategyId", "value", "totalDays", 20), System.currentTimeMillis(), 0));

            var fromB = b.get(id).orElseThrow();
            assertEquals(JobStore.RUNNING, fromB.state(), "B 必须能看到 A 提交的任务");
            assertEquals("value", fromB.data().get("strategyId"));
            assertEquals(id, b.running("backtest").orElseThrow().id());

            assertTrue(b.cancel(id, "B 取消"), "B 必须能取消 A 提交的任务");
            assertTrue(a.isCancelled(id), "A 必须看到 B 的取消结果");

            // 取消是终态：A 的迟到写入不能把它翻回 RUNNING/DONE
            a.save(new JobStore.Job(id, "backtest", JobStore.DONE, 100, "done",
                Map.of(), System.currentTimeMillis(), 0));
            assertEquals(JobStore.CANCELLED, b.get(id).orElseThrow().state());

            String leftover = "it-job-leftover-" + System.nanoTime();
            a.save(new JobStore.Job(leftover, "batch-score", JobStore.RUNNING, 0, "running",
                Map.of(), System.currentTimeMillis(), 0));
            assertTrue(b.interruptRunning("batch-score", "重启") >= 1);
            assertEquals(JobStore.INTERRUPTED, a.get(leftover).orElseThrow().state(),
                "重启后残留 RUNNING 必须改成 INTERRUPTED");
            assertFalse(a.isCancelled(leftover), "中断不是取消");
            assertTrue(b.cancel(leftover, "取消被误标的残留"),
                "启动清理误标后，跨副本取消不能被挡住");
            assertEquals(JobStore.CANCELLED, a.get(leftover).orElseThrow().state());
        } finally {
            secondary.close();
        }
    }


    @Test
    void watchlistConcurrentUpdatesDoNotLoseEachOther() throws Exception {
        var db = db();
        var a = new PostgresWatchlistStore(db);
        var secondary = new CloudDatabase(
            SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties()));
        try {
            var b = new PostgresWatchlistStore(secondary);
            String account = "it-wl-" + System.nanoTime();
            a.save(account, Market.CN, java.util.Set.of("600519"));

            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var f1 = pool.submit(() -> a.update(account, Market.CN,
                    set -> { set.add("000001"); return set; }));
                var f2 = pool.submit(() -> b.update(account, Market.CN,
                    set -> { set.add("000002"); return set; }));
                f1.get(); f2.get();
            } finally {
                pool.shutdownNow();
            }
            var merged = a.load(account, Market.CN);
            assertTrue(merged.containsAll(java.util.Set.of("600519", "000001", "000002")),
                "两个副本的并发添加都必须保留: " + merged);
        } finally {
            secondary.close();
        }
    }


    @Test
    void memoryConcurrentWritesDoNotLoseEntries() throws Exception {
        var db = db();
        var a = new AgentMemoryStore(new PostgresMemoryRepository(db));
        var secondary = new CloudDatabase(
            SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties()));
        try {
            var b = new AgentMemoryStore(new PostgresMemoryRepository(secondary));
            String account = "it-mem-" + System.nanoTime();
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var f1 = pool.submit(() -> a.remember(account, "note", "并发记忆 A", "test"));
                var f2 = pool.submit(() -> b.remember(account, "note", "并发记忆 B", "test"));
                f1.get(); f2.get();
            } finally {
                pool.shutdownNow();
            }
            // 独立 reader：模拟另一个副本在 TTL 外重新读取；写缓存不是跨副本真相。
            var reader = new AgentMemoryStore(new PostgresMemoryRepository(db));
            var texts = reader.all(account).stream().map(AgentMemoryStore.Entry::text).toList();
            assertTrue(texts.contains("并发记忆 A"), texts.toString());
            assertTrue(texts.contains("并发记忆 B"), texts.toString());
        } finally {
            secondary.close();
        }
    }


    @Test
    void portfolioVersionCasRejectsStaleSnapshot() {
        var db = db();
        var repo = new PostgresPortfolioRepository(db);
        String account = "it-pf-" + System.nanoTime();
        var initial = repo.load(account);
        assertEquals(0, initial.version());
        repo.save(account, initial, 0);

        assertThrows(com.jujin.agent.quant.portfolio.PortfolioRepository.ConflictException.class,
            () -> repo.save(account, initial, 0),
            "旧版本快照不能覆盖新交易");
    }

}
