package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.TechRow;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FactorWriteSessionTest {

    private CloudDatabase db;
    private CloudDataVersionStore versions;
    private PostgresFactorStore store;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
        store = new PostgresFactorStore(db, versions, new CloudFactorCatalog(db));
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DELETE FROM cloud_data_version WHERE dataset IN (?, ?)",
                PostgresFactorStore.FACTOR_DATASET, PostgresFactorStore.TECH_DATASET);
            db.db().execute("DELETE FROM cloud_data_ingest WHERE source LIKE 'precompute:%'");
            db.db().execute("DELETE FROM cloud_factor_v2");
            db.db().execute("DELETE FROM cloud_tech_v2");
            db.db().execute("DELETE FROM cloud_factor_key");
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void commitPromotesFactorAndTechTogether() {
        var date = LocalDate.parse("2026-11-03");
        var session = store.begin("job-1");
        store.upsertFactorsBatch(List.of(new FactorRow("600519", date,
            Map.of("MOMENTUM", 10.5, "VALUE", 20.0), 2)));
        store.upsertTechBatch(List.of(new TechRow("600519", date,
            "{\"RSI\":66.0}")));
        session.commit();

        assertTrue(versions.active(PostgresFactorStore.FACTOR_DATASET).isPresent());
        assertTrue(versions.active(PostgresFactorStore.TECH_DATASET).isPresent());
        assertEquals(10.5, store.getFactors("600519", date).get("MOMENTUM"));
        assertEquals(66.0, store.getAllTechForDate(date).get("600519").get("RSI"));
    }

    /**
     * 跨线程写入（pref-writer / tech-writer）必须经 session.runScoped 落到本次 staging ingest：
     * 旧实现用 ThreadLocal 识别 session，writer 线程读不到 → 写进 active version，
     * commit 时 staging 为空（no rows written），新版本永远 promote 不了。
     */
    @Test
    void writerThreadWritesStayInStagingSessionAndPromote() throws Exception {
        var date = LocalDate.parse("2026-11-03");
        var old = store.begin("job-old");
        store.upsertFactorsBatch(List.of(new FactorRow("600519", date,
            Map.of("MOMENTUM", 1.0), 1)));
        store.upsertTechBatch(List.of(new TechRow("600519", date, "{\"RSI\":60.0}")));
        old.commit();
        long oldFactorIngest = versions.active(PostgresFactorStore.FACTOR_DATASET)
            .orElseThrow().ingestId();

        var session = store.begin("job-new");
        var worker = Thread.ofPlatform().start(() -> session.runScoped(() -> {
            store.upsertFactorsBatch(List.of(new FactorRow("600519", date,
                Map.of("MOMENTUM", 2.0), 1)));
            store.upsertTechBatch(List.of(new TechRow("600519", date, "{\"RSI\":77.0}")));
        }));
        worker.join();
        session.commit();

        long newFactorIngest = versions.active(PostgresFactorStore.FACTOR_DATASET)
            .orElseThrow().ingestId();
        assertNotEquals(oldFactorIngest, newFactorIngest, "staging 有行才能 promote 成新 active");
        assertEquals(2.0, store.getFactors("600519", date).get("MOMENTUM"));
        assertEquals(77.0, store.getAllTechForDate(date).get("600519").get("RSI"));
    }

    @Test
    void failKeepsOldActiveVersion() {
        var date = LocalDate.parse("2026-11-03");
        var first = store.begin("job-old");
        store.upsertFactorsBatch(List.of(new FactorRow("600519", date,
            Map.of("MOMENTUM", 1.0), 1)));
        first.commit();
        var old = versions.active(PostgresFactorStore.FACTOR_DATASET).orElseThrow();

        var second = store.begin("job-new");
        store.upsertFactorsBatch(List.of(new FactorRow("600519", date,
            Map.of("MOMENTUM", 2.0), 1)));
        second.fail(new IllegalStateException("boom"));

        assertEquals(old.ingestId(),
            versions.active(PostgresFactorStore.FACTOR_DATASET).orElseThrow().ingestId());
        assertEquals(1.0, store.getFactors("600519", date).get("MOMENTUM"));
    }
}
