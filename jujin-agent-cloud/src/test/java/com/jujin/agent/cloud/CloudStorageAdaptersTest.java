package com.jujin.agent.cloud;

import com.jujin.agent.abilities.portfolio.PortfolioPort;
import com.jujin.agent.abilities.portfolio.PortfolioService;
import com.jujin.agent.account.WatchlistPort;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.PostgresMemoryRepository;
import com.jujin.agent.cloud.store.PostgresPortfolioRepository;
import com.jujin.agent.cloud.store.PostgresSessionStore;
import com.jujin.agent.cloud.store.PostgresWatchlistStore;
import com.jujin.agent.runtime.event.EventProtocol;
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

/** Postgres 端口实现的契约测试：用 H2 PostgreSQL 模式验证 SQL/迁移，不依赖外部 PG。 */
class CloudStorageAdaptersTest {

    private static final List<String> KEYS = List.of(
        "agent.cloud.postgres.url", "agent.cloud.postgres.username",
        "agent.cloud.postgres.password");
    private CloudDatabase database;

    @BeforeEach
    void setUp() {
        System.setProperty("agent.cloud.postgres.url",
            "jdbc:h2:mem:cloud-adapters-" + System.nanoTime()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        System.setProperty("agent.cloud.postgres.username", "sa");
        System.setProperty("agent.cloud.postgres.password", "");
        database = new CloudDatabase(
            SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties()));
    }

    @AfterEach
    void tearDown() {
        if (database != null) database.close();
        KEYS.forEach(System::clearProperty);
    }

    @Test
    void watchlistIsAccountScopedAndPersisted() {
        WatchlistPort port = new PostgresWatchlistStore(database);
        port.save("local", Market.CN, Set.of("600519"));
        port.save("family", Market.CN, Set.of("000001"));

        assertEquals(Set.of("600519"), port.load("local", Market.CN));
        assertEquals(Set.of("000001"), port.load("family", Market.CN));
        var updated = port.update("local", Market.CN, s -> {
            s.add("000858");
            return s;
        });
        assertEquals(Set.of("600519", "000858"), updated);
    }

    @Test
    void portfolioSnapshotRoundTripsThroughService() {
        PortfolioPort port = new PortfolioService(new PostgresPortfolioRepository(database));
        var result = new com.jujin.agent.assess.core.DiagnosisResult(
            "600519", "贵州茅台", "2026-11-12", com.jujin.agent.assess.core.DiagnosisResult.Decision.BUY,
            BigDecimal.valueOf(0.8), "r", List.of(), "", "", "", "",
            BigDecimal.valueOf(50), "", "", "", null, "[]", false, "");
        var trade = port.execute("local", result, new BigDecimal("100.00"), Market.CN);
        assertNotNull(trade);
        var state = port.state("local");
        assertEquals(1, state.holdings().size());
        assertEquals(0, port.state("family").holdings().size());
    }

    @Test
    void memorySnapshotRoundTrips() {
        AgentMemoryStore store = new AgentMemoryStore(new PostgresMemoryRepository(database));
        var saved = store.remember("local", AgentMemoryStore.KIND_PREFERENCE, "只做中线", "test");
        assertNotNull(saved);
        assertTrue(store.injectForPrompt("local").contains("只做中线"));
        assertTrue(store.isEmpty("family"));
    }

    @Test
    void sessionEventsAndQueuesArePersisted() {
        var store = new PostgresSessionStore(database);
        long seq = store.nextSeq("local", "s1");
        store.append("local", "s1", new EventProtocol.Envelope(
            EventProtocol.VERSION, seq, "turn_started", System.currentTimeMillis(),
            Map.of("turn", 1)));
        store.heartbeat("local", "s1");

        assertTrue(store.exists("local", "s1"));
        assertTrue(store.live("local", "s1", 60_000));
        assertEquals(1, store.events("local", "s1").size());
        assertFalse(store.exists("family", "s1"), "同 sessionId 不同账户必须隔离");

        store.saveQueue("local", "s1", new SessionStore.SavedQueue(
            List.of(new SessionStore.QueuedItem("等待", false, 1L, true)), true));
        var queue = store.loadQueue("local", "s1");
        assertTrue(queue.paused());
        assertEquals(1, queue.items().size());
        assertEquals(1, store.pendingQueues().size());
    }
}
