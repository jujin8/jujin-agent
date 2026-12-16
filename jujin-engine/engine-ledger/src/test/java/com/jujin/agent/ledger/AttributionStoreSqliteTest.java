package com.jujin.agent.ledger;

import com.jujin.agent.ledger.model.LedgerModels.RecordedDecision;
import com.jujin.agent.ledger.model.LedgerModels.RoleContext;
import com.jujin.agent.storage.port.Decision;
import com.jujin.agent.storage.port.NodeRun;
import com.jujin.agent.storage.port.RoleOpinion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 用临时 SQLite 作为账户库 fake，验证账本 SQL 的真实读写语义。 */
class AttributionStoreSqliteTest {

    private LedgerFakeDatabase accounts;
    private AttributionStore store;

    @BeforeEach
    void setUp(@TempDir Path dir) {
        accounts = new LedgerFakeDatabase(dir.resolve("account.db"));
        store = new AttributionStore(accounts);
    }

    @AfterEach
    void tearDown() {
        accounts.close();
    }

    private static Decision decision(LocalDate date, String decision) {
        return new Decision(date, "CN", "600519", "value", "trend",
            decision, 20, 0.73);
    }

    @Test
    void decisionLedgerWritesReadsAndBackfills() {
        var d = LocalDate.of(2026, 12, 1);
        store.recordDecision("local", "diag-1", decision(d, "BUY"), "diagnosis",
            "OK", 7, null);
        store.recordDecision("local", "diag-2", decision(d.plusDays(1), "HOLD"), "backtest");

        assertEquals(2, store.decisionCount("local"));
        var recent = store.recentDecisions("local", null, null, 10);
        assertEquals(2, recent.size());
        assertEquals("HOLD", recent.getFirst().decision());

        store.backfillDecision("local", "diag-1", 10, 0.12, 0.03, -0.04);
        assertEquals(1, store.backfilledCount("local"));
        var row = store.backfilledDecisions("local", 10).getFirst();
        assertEquals(0.12, row.ret());
        assertEquals(0.03, row.excess());
        assertEquals(-0.04, row.mae());
        assertEquals(10, row.horizonDays());
    }

    @Test
    void batchDecisionsAreIdempotent() {
        var batch = List.of(
            new RecordedDecision("b-1", decision(LocalDate.of(2026, 11, 1), "BUY")),
            new RecordedDecision("b-2", decision(LocalDate.of(2026, 11, 2), "SELL")));
        store.recordDecisions("local", "backtest", batch);
        store.recordDecisions("local", "backtest", batch);
        assertEquals(2, store.decisionCount("local"));
        assertEquals(2, store.recentDecisions("local", null, "backtest", 10).size());
    }

    @Test
    void nodeAttributionRecordsSlowestAndAggregates() {
        var d = LocalDate.of(2026, 12, 1);
        store.recordNode("local", new NodeRun(d, "CN", "600519", "value",
            "research", "研究", 120, true, null));
        store.recordNode("local", new NodeRun(d, "CN", "600519", "value",
            "pm", "PM", 30, false, "boom"));
        store.recordNode("local", new NodeRun(d.plusDays(1), "CN", "000001", "value",
            "research", "研究", 80, true, null));

        var slowest = store.slowestNodes("local", d, "CN", "600519", "value", 10);
        assertEquals(2, slowest.size());
        assertEquals("research", slowest.getFirst().node());
        assertEquals(2, store.runCount("local"));
        assertTrue(store.latestRun("local", null).isPresent());
        assertTrue(store.avgNodeCost("local", 10).stream()
            .anyMatch(c -> c.node().equals("research")));
    }

    @Test
    void roleVerdictsAndStats() {
        var d = LocalDate.of(2026, 11, 1);
        store.recordRoleOpinions("local", "diag-1", new RoleOpinion(d, "CN", "600519",
            "fundamental", "BULLISH", "看好"));
        store.recordRoleOpinions("local", "diag-2", new RoleOpinion(d.plusDays(1), "CN", "600519",
            "fundamental", "BEARISH", "看空"));

        assertEquals(2, store.pendingRoleVerdicts("local", d.plusDays(5), 10).size());
        store.backfillRoleVerdict("local", "diag-1", "fundamental", 10, 0.08, true,
            0.8, "HIT", new RoleContext(50.0, 0.02, 0.01, 0.02));
        store.backfillRoleVerdict("local", "diag-2", "fundamental", 10, -0.04, false,
            0.6, "MISS", new RoleContext(20.0, -0.06, -0.02, 0.04));

        var samples = store.roleSamples("local", "fundamental", "BULLISH");
        assertEquals(1, samples.size());
        assertTrue(samples.getFirst().hit());
        assertFalse(store.roleStats("local").isEmpty());
        assertFalse(store.roleStats("local", "pos").isEmpty());
    }

    @Test
    void roleSamplesFilterBySliceAndPendingLookupByDiagnosis() {
        var d = LocalDate.of(2026, 11, 1);
        store.recordRoleOpinions("local", "diag-1", new RoleOpinion(d, "CN", "600519",
            "fundamental", "BULLISH", "看好"));
        store.recordRoleOpinions("local", "diag-2", new RoleOpinion(d.plusDays(1), "CN", "600519",
            "fundamental", "BULLISH", "看好"));
        assertEquals(1, store.pendingRoleVerdictsForDiagnosis("local", "diag-1", d.plusDays(5)).size());
        store.backfillRoleVerdict("local", "diag-1", "fundamental", 10, 0.08, true,
            0.8, "HIT", new RoleContext(80.0, 0.02, 0.01, 0.04));
        store.backfillRoleVerdict("local", "diag-2", "fundamental", 10, -0.04, false,
            0.6, "MISS", new RoleContext(20.0, -0.06, -0.02, 0.01));
        assertEquals(1, store.roleSamples("local", "fundamental", "BULLISH", "pos", "high").size());
        assertEquals("diag-1",
            store.roleSamples("local", "fundamental", "BULLISH", "pos", "high").getFirst().diagnosisId());
        assertEquals("diag-2",
            store.roleSamples("local", "fundamental", "BULLISH", "pos", "low").getFirst().diagnosisId());
        assertEquals("diag-1",
            store.roleSamples("local", "fundamental", "BULLISH", "vol", "high").getFirst().diagnosisId());
        assertTrue(store.roleSamples("local", "fundamental", "BULLISH", "vol", "low").size() == 1);
    }

    @Test
    void invalidationKindsCountAndMergeAccounts() {
        store.recordInvalidationKinds("local", "[{\"kind\":\"price_below\"},{\"kind\":\"event\"}]");
        store.recordInvalidationKinds("local", "[{\"kind\":\"price_below\"}]");
        var kinds = store.invalidationKinds("local");
        assertEquals(2, kinds.size());
        assertEquals("price_below", kinds.getFirst().kind());
        assertEquals(2, kinds.getFirst().n());

        store.recordInvalidationKinds("other", "[{\"kind\":\"price_below\"}]");
        var all = store.invalidationKindsAll(new String[]{"local", "other"});
        assertEquals(3, all.getFirst().n());
    }
}
