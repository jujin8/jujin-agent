package com.jujin.agent.cloud;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.account.model.Alert;

import com.jujin.agent.quant.portfolio.PortfolioPort;
import com.jujin.agent.quant.portfolio.PortfolioService;
import com.jujin.agent.account.port.WatchlistPort;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.session.PostgresApprovalGrantStore;
import com.jujin.agent.cloud.store.diagnosis.PostgresDiagnosisStore;
import com.jujin.agent.cloud.store.session.PostgresTurnLeaseStore;
import com.jujin.agent.cloud.store.session.PostgresAsyncRunningStore;
import com.jujin.agent.cloud.store.session.PostgresAsyncSlotStore;
import com.jujin.agent.cloud.store.session.PostgresTurnQueueBackend;
import com.jujin.agent.cloud.store.session.PostgresSteerMailboxBackend;
import com.jujin.agent.cloud.store.account.PostgresMemoryRepository;
import com.jujin.agent.cloud.store.account.PostgresAccountDirectory;
import com.jujin.agent.cloud.store.account.PostgresAccountDatabases;
import com.jujin.agent.cloud.store.scheduler.PostgresScheduleStore;
import com.jujin.agent.cloud.store.account.PostgresUserProfileStore;
import com.jujin.agent.cloud.store.account.PostgresPortfolioRepository;
import com.jujin.agent.cloud.store.session.PostgresSessionStore;
import com.jujin.agent.cloud.store.account.PostgresAlertStore;
import com.jujin.agent.cloud.store.diagnosis.PostgresNodeDetailStore;
import com.jujin.agent.cloud.store.diagnosis.PostgresDiagnosisMemoryStore;
import com.jujin.agent.cloud.store.object.PostgresObjectStorage;
import com.jujin.agent.cloud.store.account.PostgresWatchlistStore;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.harness.loop.TurnQueue;
import com.jujin.agent.harness.loop.SteerMailbox;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.account.profile.InvestorProfile;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.assess.store.NodeDetailStore;
import com.jujin.agent.content.docs.InboxStore;
import com.jujin.agent.scheduler.ScheduleStore;
import com.jujin.agent.ledger.store.PlaybookStore;
import com.jujin.agent.storage.model.PlaybookEntry;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Postgres 端口实现的契约测试：直接连接本机 PostgreSQL（jujin8）。 */
class CloudStorageAdaptersTest {

    private CloudDatabase database;
    private String acct;
    private String acctB;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        acct = "test-" + java.util.UUID.randomUUID();
        acctB = acct + "-b";
        database = new CloudDatabase(
            SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties()));
    }

    @AfterEach
    void tearDown() {
        if (database != null) database.close();
        PostgresTestSupport.clear();
    }

    @Test
    void watchlistIsAccountScopedAndPersisted() {
        WatchlistPort port = new PostgresWatchlistStore(database);
        port.save(acct, Market.CN, Set.of("600519"));
        port.save(acctB, Market.CN, Set.of("000001"));

        assertEquals(Set.of("600519"), port.load(acct, Market.CN));
        assertEquals(Set.of("000001"), port.load(acctB, Market.CN));
        var updated = port.update(acct, Market.CN, s -> {
            s.add("000858");
            return s;
        });
        assertEquals(Set.of("600519", "000858"), updated);
    }

    @Test
    void portfolioSnapshotRoundTripsThroughService() {
        PortfolioPort port = new PortfolioService(new PostgresPortfolioRepository(database));
        var intent = new com.jujin.agent.quant.portfolio.TradeIntent(
            "2026-11-12", "600519", "贵州茅台",
            com.jujin.agent.quant.portfolio.TradeDecision.BUY,
            50, new BigDecimal("100.00"), "r");
        var trade = port.apply(acct, intent, Market.CN);
        assertNotNull(trade);
        var state = port.state(acct);
        assertEquals(1, state.holdings().size());
        assertEquals(0, port.state(acctB).holdings().size());
    }

    @Test
    void memorySnapshotRoundTrips() {
        AgentMemoryStore store = new AgentMemoryStore(new PostgresMemoryRepository(database));
        var saved = store.remember(acct, AgentMemoryStore.KIND_PREFERENCE, "只做中线", "test");
        assertNotNull(saved);
        assertTrue(store.injectForPrompt(acct).contains("只做中线"));
        assertTrue(store.isEmpty(acctB));
    }

    @Test
    void unversionedSaveReturnsActualPersistedVersion() {
        var memory = new PostgresMemoryRepository(database);
        var entry = new AgentMemoryStore.Entry("m-ver", "note", "版本测试", "t", "t", "test");
        assertEquals(1, memory.save(acct, List.of(entry), -1));
        assertEquals(2, memory.save(acct, List.of(entry), -1),
            "无版本写入走 UPDATE 后必须返回真实 version，而不是 expectedVersion(-1)+1");

        var profiles = new PostgresUserProfileStore(database);
        var profile = new InvestorProfile(acct, InvestorProfile.RiskTolerance.BALANCED,
            InvestorProfile.InvestmentHorizon.LONG_TERM, InvestorProfile.InvestmentStyle.VALUE,
            BigDecimal.valueOf(100), BigDecimal.valueOf(20),
            com.jujin.agent.storage.MarketTime.now(), com.jujin.agent.storage.MarketTime.now());
        assertEquals(1, profiles.save(profile, -1));
        assertEquals(2, profiles.save(profile, -1));
    }

    @Test
    void profileAndAccountDirectoryRoundTrip() {
        var profiles = new PostgresUserProfileStore(database);
        var p = new InvestorProfile(acct, InvestorProfile.RiskTolerance.BALANCED,
            InvestorProfile.InvestmentHorizon.LONG_TERM, InvestorProfile.InvestmentStyle.VALUE,
            BigDecimal.valueOf(100), BigDecimal.valueOf(20),
            com.jujin.agent.storage.MarketTime.now(), com.jujin.agent.storage.MarketTime.now());
        profiles.save(p);
        assertEquals("BALANCED", profiles.load(acct).orElseThrow().riskTolerance().name());
        assertFalse(profiles.exists(acctB));

        var dir = new PostgresAccountDirectory(database);
        var req = new RequestAccount("user_1", "acc_1", "req_1", Set.of());
        var found = RequestContext.call(req, () -> dir.find("acc_1"));
        assertTrue(found.isPresent());
        assertTrue(RequestContext.call(req, () -> dir.find("acc_2")).isEmpty());
    }

    @Test
    void scheduleStoreRoundTripsAndClaims() {
        var store = new PostgresScheduleStore(database);
        var s = store.create(acct, "sch-1", "晨报", "分析 600519", "0 9 * * 1-5", 1000L);
        assertEquals("晨报", s.name());
        assertTrue(store.claimDue(acct, "sch-1", 1000L));
        assertFalse(store.claimDue(acct, "sch-1", 1000L));
        store.finish(acct, "sch-1", 2000L, true, null);
        assertEquals(2000L, store.get(acct, "sch-1").nextFireAt());
        String runId = "run-" + java.util.UUID.randomUUID();
        store.beginRun(acct, runId, "sch-1", 3000L);
        store.heartbeat(acct, runId);
        store.closeRun(acct, runId, "ok", true, "done", null, false, null);
        assertEquals(1, store.runs(acct, "sch-1", 10).size());
        assertTrue(store.list(acct).size() == 1);
        assertTrue(store.list(acctB).isEmpty());
    }

    @Test
    void scheduleFailuresBackOffAndAutoDisable() {
        var store = new PostgresScheduleStore(database);
        store.create(acct, "sch-fail", "失败任务", "p", "0 9 * * *", 1000L);

        assertTrue(store.claimDue(acct, "sch-fail", 1000L));
        store.finish(acct, "sch-fail", 1500L, false, "boom");
        var first = store.get(acct, "sch-fail");
        assertEquals(1, first.failureCount());
        assertFalse(first.paused());

        assertTrue(store.claimDue(acct, "sch-fail", 1500L));
        store.finish(acct, "sch-fail", 2000L, false, "boom");
        assertEquals(2, store.get(acct, "sch-fail").failureCount());

        assertTrue(store.claimDue(acct, "sch-fail", 2000L));
        store.finish(acct, "sch-fail", 0L, false, "boom");
        var disabled = store.get(acct, "sch-fail");
        assertEquals(3, disabled.failureCount());
        assertTrue(disabled.paused());
        assertEquals(0L, disabled.nextFireAt());
        assertTrue((Boolean) store.describe(disabled).get("autoDisabled"));

        assertTrue(store.setPaused(acct, "sch-fail", false, 5000L));
        assertEquals(0, store.get(acct, "sch-fail").failureCount());
        assertFalse(store.get(acct, "sch-fail").paused());
    }

    @Test
    void diagnosisHistoryRoundTrips() {
        var store = new PostgresDiagnosisStore(database, null, java.time.Clock.systemDefaultZone());
        var result = new DiagnosisResult(
            "600519", "贵州茅台", com.jujin.agent.storage.MarketTime.today().toString(),
            DiagnosisResult.Decision.BUY, BigDecimal.valueOf(0.8), "r", List.of(), "", "", "", "",
            BigDecimal.valueOf(50), "", "", "", null, "[]", false, "");
        store.save(acct, result, Market.CN, "value", "fp-1");
        assertTrue(store.loadLatest(acct, "600519", Market.CN, "value").isPresent());
        assertTrue(store.findCached(acct, "600519", Market.CN, "value", "fp-1").isPresent());
        assertEquals(1, store.query(acct, "600519", 10).size());
        assertTrue(store.loadLatest(acctB, "600519", Market.CN, "value").isEmpty());
    }

    @Test
    void oldSessionPartitionsAreArchivedAndDropped() {
        var store = new PostgresSessionStore(database);
        long oldAt = java.time.LocalDate.of(2020, 1, 15).atStartOfDay(java.time.ZoneOffset.UTC)
            .toInstant().toEpochMilli();
        long oldSeq = store.nextSeq(acct, "old");
        store.append(acct, "old", new EventProtocol.Envelope(
            EventProtocol.VERSION, oldSeq, "turn_started", oldAt, Map.of("turn", 1)));
        long newSeq = store.nextSeq(acct, "new");
        store.append(acct, "new", new EventProtocol.Envelope(
            EventProtocol.VERSION, newSeq, "turn_started", System.currentTimeMillis(), Map.of("turn", 1)));

        assertTrue(store.archiveOldPartitions(1) >= 1);
        assertTrue(store.events(acct, "old").isEmpty(), "归档后旧分区不再出现在在线读取");
        assertEquals(1, store.events(acct, "new").size(), "当前分区不受影响");
    }

    @Test
    void archiveFailsAtomicallyWhenPartitionDropFails() {
        var store = new PostgresSessionStore(database);
        long oldAt = java.time.LocalDate.of(2020, 1, 15)
            .atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli();
        store.append(acct, "archive-atomic", new EventProtocol.Envelope(
            EventProtocol.VERSION, store.nextSeq(acct, "archive-atomic"),
            "turn_started", oldAt, Map.of("turn", 1)));
        String month = java.time.YearMonth.from(
            java.time.Instant.ofEpochMilli(oldAt).atZone(java.time.ZoneOffset.UTC))
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMM"));
        String table = "cloud_session_event_" + month;
        database.db().execute("CREATE VIEW fail_drop AS SELECT * FROM " + table);
        try {
            assertThrows(RuntimeException.class, () -> store.archiveOldPartitions(1),
                "DROP 失败应整月回滚并抛错");

            long archived = database.db().query("SELECT COUNT(*) AS n "
                    + "FROM cloud_session_event_archive WHERE session_id = 'archive-atomic'")
                .one(Long.class).orElse(0L);
            assertEquals(0L, archived, "归档行必须随事务回滚");
            long meta = database.db().query("SELECT COUNT(*) AS n "
                    + "FROM cloud_session_event_partition WHERE partition_month = ?", month)
                .one(Long.class).orElse(0L);
            assertEquals(1L, meta, "分区元数据不能被删");
            long still = database.db().query("SELECT COUNT(*) AS n FROM " + table)
                .one(Long.class).orElse(0L);
            assertTrue(still > 0, "分区表不能被删");
        } finally {
            database.db().execute("DROP VIEW IF EXISTS fail_drop");
        }
    }

    @Test
    void archiveLeaderLeaseIsExclusive() throws Exception {
        var store = new PostgresSessionStore(database);
        assertTrue(store.acquireArchiveLease("replica-A", 60_000L));
        assertFalse(store.acquireArchiveLease("replica-B", 60_000L),
            "同一时刻只能有一个归档 leader");
        store.releaseArchiveLease("replica-A");
        assertTrue(store.acquireArchiveLease("replica-B", 60_000L),
            "释放后其他副本可以接管");

        // 过期租约可被抢占
        store.releaseArchiveLease("replica-B");
        assertTrue(store.acquireArchiveLease("replica-A", 500L));
        assertFalse(store.acquireArchiveLease("replica-B", 60_000L),
            "active lease 不能被抢");
        Thread.sleep(600);
        assertTrue(store.acquireArchiveLease("replica-B", 60_000L));
        store.releaseArchiveLease("replica-B");
    }

    @Test
    void turnLeaseAndApprovalsAreShared() {
        var key = SessionKey.of(acct, "s");
        var leases = new PostgresTurnLeaseStore(database);
        assertTrue(leases.tryStart(key, 1L));
        assertFalse(leases.tryStart(key, 2L), "同一会话只能有一轮");
        assertTrue(leases.isRunning(key));
        leases.heartbeat(key, 1L);
        assertTrue(leases.cancel(key));
        assertTrue(leases.isCancelled(key));
        assertTrue(leases.markStall(key));
        assertFalse(leases.markStall(key), "同一段卡住只通知一次");
        leases.finish(key, 1L);
        assertFalse(leases.isRunning(key));

        var grants = new PostgresApprovalGrantStore(database);
        grants.grant(key, "save_report");
        assertTrue(grants.isGranted(key, "save_report"));
        assertEquals(List.of("save_report"), grants.granted(key));
        grants.revoke(key, "save_report");
        assertFalse(grants.isGranted(key, "save_report"));

        grants.grant(key, "ttl-tool", 1);
        try { Thread.sleep(5); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        assertFalse(grants.isGranted(key, "ttl-tool"), "过期授权不能再放行");
        grants.purgeExpired(System.currentTimeMillis());
    }

    @Test
    void turnLeaseCancelAndStallAreGenerationFenced() {
        var key = SessionKey.of(acct, "lease-fence");
        var leases = new PostgresTurnLeaseStore(database);
        assertTrue(leases.tryStart(key, 1L));
        assertTrue(leases.cancel(key));
        leases.clearCancel(key, 2L);
        assertTrue(leases.isCancelled(key), "错误 generation 不能清除当前 Stop");
        leases.clearCancel(key, 1L);
        assertFalse(leases.isCancelled(key));

        assertTrue(leases.markStall(key, 1L));
        assertFalse(leases.markStall(key, 1L), "同一段卡住只通知一次");
        leases.clearStall(key, 1L);

        // 让旧租约过期，由 generation=2 接管（模拟跨副本旧 worker 仍在心跳）。
        database.db().execute(
            "UPDATE cloud_turn_lease SET expires_at = 0 WHERE account_id = ? AND session_id = ?",
            acct, "lease-fence");
        assertTrue(leases.tryStart(key, 2L));
        leases.clearStall(key, 2L);
        assertTrue(leases.markStall(key, 2L));
        leases.clearStall(key, 1L);
        assertFalse(leases.markStall(key, 2L), "旧 generation 不能清掉新轮 stall 标记");
        leases.clearStall(key, 2L);
        assertFalse(leases.markStall(key, 1L), "旧 generation 不能给新租约打标记");
        assertTrue(leases.markStall(key, 2L));

        leases.finish(key, 2L);
        assertFalse(leases.markStall(key, 2L), "租约释放后不能打 stall 标记");
    }

    @Test
    void turnQueueAndSteerMailboxAreShared() {
        var key = SessionKey.of(acct, "s");
        var queue = new TurnQueue(new PostgresTurnQueueBackend(database));
        var item = new TurnQueue.Item(acct, "s", "排队", false);
        assertEquals(1, queue.offer(item));
        assertEquals(1, queue.size(key));
        queue.pause(key);
        assertNull(queue.poll(key), "暂停时不能取队头");
        queue.resume(key);
        assertEquals("排队", queue.poll(key).message());
        assertEquals(0, queue.size(key));
        queue.restore(acct, "s", List.of(item), false);
        assertTrue(queue.isPaused(key), "restore 后必须暂停");
        assertEquals(1, queue.peekAll(key).size());

        var steer = new SteerMailbox(new PostgresSteerMailboxBackend(database));
        var note = steer.offer(key, "补充");
        assertNotNull(note);
        assertEquals(1, steer.size(key));
        assertEquals(List.of(note.id()), steer.drain(key).stream().map(n -> n.id()).toList());
        assertEquals(0, steer.size(key));
    }

    @Test
    void asyncRunningAndQueueLimitAreShared() {
        var key = SessionKey.of(acct, "async");
        var running = new PostgresAsyncRunningStore(database);
        assertTrue(running.add(key));
        assertFalse(running.add(key));
        assertTrue(running.contains(key));
        assertTrue(running.touch(key), "运行中的异步任务应能续期");
        running.remove(key);
        assertFalse(running.touch(key), "删除后不能再续期");

        var queue = new TurnQueue(new PostgresTurnQueueBackend(database));
        for (int i = 0; i < TurnQueue.MAX_PER_SESSION; i++) {
            assertTrue(queue.offer(new TurnQueue.Item(acct, "async", "m" + i, false)) > 0);
        }
        assertEquals(-1, queue.offer(new TurnQueue.Item(acct, "async", "overflow", false)),
            "第 9 条必须被上限拒绝");
    }

    @Test
    void asyncSlotsAreGlobalAcrossReplicas() {
        database.db().execute("UPDATE cloud_async_slot SET owner = NULL, expires_at = 0");
        var a = new PostgresAsyncSlotStore(database, 2);
        var b = new PostgresAsyncSlotStore(database, 2);
        int s1 = a.tryAcquire("owner-a", 60_000L);
        int s2 = b.tryAcquire("owner-b", 60_000L);
        assertTrue(s1 >= 0 && s2 >= 0);
        assertEquals(-1, a.tryAcquire("owner-c", 60_000L), "全局槽满后必须拒绝");
        assertTrue(b.touch(s2, "owner-b", 60_000L));
        a.release(s1, "owner-a");
        assertTrue(b.tryAcquire("owner-c", 60_000L) >= 0);
    }

    @Test
    void playbookStoreUsesSharedAccountDatabase() {
        var store = new PlaybookStore(new PostgresAccountDatabases(database));
        var entry = new PlaybookEntry("pb-" + java.util.UUID.randomUUID(), "technical",
            "trend", "BULLISH", "测试发现", "测试规则", 3, 1, 0.02, "[]",
            "candidate", 1, null, null, null,
            com.jujin.agent.storage.MarketTime.now(), null, null);
        assertTrue(store.createCandidate(acct, entry));
        assertEquals(1, store.list(acct, null).size());
        assertTrue(store.list(acctB, null).isEmpty());
    }

    @Test
    void sessionEventsAndQueuesArePersisted() {
        var store = new PostgresSessionStore(database);
        long seq = store.nextSeq(acct, "s1");
        store.append(acct, "s1", new EventProtocol.Envelope(
            EventProtocol.VERSION, seq, "turn_started", System.currentTimeMillis(),
            Map.of("turn", 1)));
        store.heartbeat(acct, "s1");

        assertTrue(store.exists(acct, "s1"));
        assertTrue(store.live(acct, "s1", 60_000));
        assertEquals(1, store.events(acct, "s1").size());
        assertFalse(store.exists(acctB, "s1"), "同 sessionId 不同账户必须隔离");

        // 两个 store 实例模拟两个副本：seq 必须由数据库行锁串行分配
        var replica2 = new PostgresSessionStore(database);
        long s2 = replica2.nextSeq(acct, "s1");
        assertEquals(seq + 1, s2);
        replica2.append(acct, "s1", new EventProtocol.Envelope(
            EventProtocol.VERSION, s2, "turn_started", System.currentTimeMillis(), Map.of("turn", 2)));
        assertEquals(2, store.events(acct, "s1").size());

        store.saveQueue(acct, "s1", new SessionStore.SavedQueue(
            List.of(new SessionStore.QueuedItem("等待", false, 1L, true)), true));
        var queue = store.loadQueue(acct, "s1");
        assertTrue(queue.paused());
        assertEquals(1, queue.items().size());
        assertTrue(store.pendingQueues().stream()
            .anyMatch(q -> q.accountId().equals(acct) && q.sessionId().equals("s1")));
    }
    @Test
    void sessionPurgeRemovesOnlineEventsAndSessionRow() {
        var store = new PostgresSessionStore(database);
        long seq = store.nextSeq(acct, "purge");
        store.append(acct, "purge", new EventProtocol.Envelope(
            EventProtocol.VERSION, seq, "message", System.currentTimeMillis(),
            Map.of("role", "user", "text", "删")));

        assertTrue(store.exists(acct, "purge"));
        assertTrue(store.purge(acct, "purge"));
        assertFalse(store.exists(acct, "purge"));
        assertTrue(store.events(acct, "purge").isEmpty());
        assertTrue(store.sessions(acct).stream().noneMatch(m -> "purge".equals(m.sessionId())));
        assertFalse(store.purge(acct, "purge"), "重复删除应返回 false");
    }


    @Test
    void alertsAndNodeDetailsAreAccountScoped() {
        var alerts = new PostgresAlertStore(database);
        alerts.save(acct, List.of(new com.jujin.agent.account.model.Alert(
            "600519", "贵州茅台", BigDecimal.valueOf(1800), "above", false)));
        assertEquals(1, alerts.load(acct).size());
        assertTrue(alerts.load(acctB).isEmpty());
        assertEquals(List.of(acct), alerts.accounts().stream()
            .filter(a -> a.equals(acct) || a.equals(acctB)).toList());

        var details = new PostgresNodeDetailStore(database);
        var nodes = Map.of("pm", new NodeDetailStore.Detail("最终结论", 100, "bullish", "HOLD"));
        details.save(acct, "600519", Market.CN, "value", "full",
            java.time.LocalDate.of(2026, 1, 5), nodes);
        assertTrue(details.exists(acct, "600519", Market.CN, "value", "full",
            java.time.LocalDate.of(2026, 1, 5)));
        assertEquals("HOLD", details.load(acct, "600519", Market.CN, "value", "full",
            java.time.LocalDate.of(2026, 1, 5)).get("pm").summary());
        assertFalse(details.exists(acctB, "600519", Market.CN, "value", "full",
            java.time.LocalDate.of(2026, 1, 5)));
    }

    @Test
    void diagnosisMemoriesAreAccountScoped() {
        var store = new PostgresDiagnosisMemoryStore(database);
        var memories = new DiagnosisMemories(store, 50, java.time.Clock.systemDefaultZone());
        var result = new DiagnosisResult(
            "600519", "贵州茅台", com.jujin.agent.storage.MarketTime.today().toString(),
            DiagnosisResult.Decision.BUY, BigDecimal.valueOf(0.8), "r", List.of(), "", "", "", "",
            BigDecimal.valueOf(50), "", "", "", null, "[]", false, "");
        memories.forAccount(acct).markPending("600519", "value", Market.CN, result);

        assertEquals(1, memories.forAccount(acct).listEntries().size());
        assertTrue(memories.forAccount(acctB).listEntries().isEmpty());
        assertTrue(memories.accounts().contains(acct));
        assertFalse(memories.accounts().contains(acctB));
    }

    @Test
    void objectStorageAndInboxAreSharedAndAccountScoped() throws Exception {
        var objects = new PostgresObjectStorage(database);
        byte[] raw = new byte[]{0x25, 0x50, 0x44, 0x46, (byte) 0xFF, 0x00, 0x10};
        objects.put("accounts", acct + "/inbox/x.pdf", raw, "application/pdf");
        assertArrayEquals(raw, objects.get("accounts", acct + "/inbox/x.pdf").orElseThrow());
        assertEquals(1, objects.list("accounts", acct + "/inbox/").size());
        assertTrue(objects.list("accounts", acctB + "/inbox/").isEmpty());
        objects.delete("accounts", acct + "/inbox/x.pdf");
        assertTrue(objects.get("accounts", acct + "/inbox/x.pdf").isEmpty());

        var inbox = new InboxStore(objects);
        inbox.put(acct, "研报.pdf", raw);
        assertEquals(1, inbox.list(acct).size());
        assertArrayEquals(raw, inbox.read(acct, "研报.pdf"));
        assertTrue(inbox.list(acctB).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> inbox.read(acctB, "研报.pdf"));
    }

    @Test
    void documentAndReportBodiesUseObjectStorage() throws Exception {
        var objects = new PostgresObjectStorage(database);
        var docs = new com.jujin.agent.content.docs.DocumentStore(objects,
            new PostgresAccountDatabases(database));
        var ref = docs.materialize(acct, com.jujin.agent.content.docs.DocumentStore.Kind.UPLOAD,
            "研报.md", "研报", "对象正文", false, null);
        assertEquals("对象正文", docs.textOf(acct, ref.sha256()).orElseThrow());
        assertTrue(docs.find(acct, ref.id()).isPresent());
        assertTrue(docs.find(acctB, ref.id()).isEmpty());
        assertTrue(objects.list("accounts", acct + "/documents/").stream()
            .anyMatch(o -> o.key().endsWith("/" + ref.sha256() + ".txt")));

        var reports = new com.jujin.agent.content.docs.ReportStore(objects,
            new PostgresAccountDatabases(database), docs);
        var draft = reports.draft(acct, "对象报告", "报告正文", List.of());
        var saved = reports.save(acct, draft.reportId(), false);
        String md = new String(objects.get("accounts", saved.mdKey()).orElseThrow(),
            java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(md.contains("报告正文"), md);
        assertEquals(2, reports.savedReports(acct).size());
        assertTrue(reports.savedReports(acctB).isEmpty());
    }

}
