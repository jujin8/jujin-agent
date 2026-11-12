package com.jujin.agent.cloud;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.PostgresAccountDatabases;
import com.jujin.agent.cloud.store.PostgresScheduleStore;
import com.jujin.agent.cloud.store.PostgresSessionStore;
import com.jujin.agent.cloud.store.PostgresTurnLeaseStore;
import com.jujin.agent.cloud.store.PostgresApprovalGrantStore;
import com.jujin.agent.cloud.store.PostgresTurnQueueBackend;
import com.jujin.agent.cloud.store.PostgresAsyncRunningStore;
import com.jujin.agent.cloud.store.PostgresSteerMailboxBackend;
import com.jujin.agent.harness.loop.TurnQueue;
import com.jujin.agent.harness.loop.SteerMailbox;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.scheduler.ScheduleStore;
import com.jujin.agent.storage.port.Decision;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 PostgreSQL 集成测试（需显式提供 JJ_TEST_POSTGRES_URL + JDBC 驱动）。
 *
 * <p>H2 的 PostgreSQL 方言不支持 `ON CONFLICT`，所以归因 upsert 与租约 CAS
 * 必须用真实 PG 验证。CI 默认没有 PG 会跳过；发布前应带 DSN 跑一次。
 */
@EnabledIfEnvironmentVariable(named = "JJ_TEST_POSTGRES_URL", matches = ".+")
class PostgresIntegrationTest {

    private CloudDatabase database;

    @AfterEach
    void cleanup() {
        if (database != null) database.close();
        System.clearProperty("agent.cloud.postgres.url");
        System.clearProperty("agent.cloud.postgres.username");
        System.clearProperty("agent.cloud.postgres.password");
    }

    private CloudDatabase db() {
        System.setProperty("agent.cloud.postgres.url", System.getenv("JJ_TEST_POSTGRES_URL"));
        System.setProperty("agent.cloud.postgres.username",
            System.getenv().getOrDefault("JJ_TEST_POSTGRES_USERNAME", "postgres"));
        System.setProperty("agent.cloud.postgres.password",
            System.getenv().getOrDefault("JJ_TEST_POSTGRES_PASSWORD", ""));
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
        var recent = ledger.recentDecisions(account, "value", 10);
        assertEquals("HOLD", recent.get(0).decision(), "第二次写入必须覆盖");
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
}
