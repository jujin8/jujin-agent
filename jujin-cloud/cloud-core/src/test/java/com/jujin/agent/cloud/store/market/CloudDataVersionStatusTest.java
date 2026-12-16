package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CloudDataVersionStatusTest {

    private CloudDatabase db;
    private CloudDataVersionStore versions;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void emptyDatasetIsSkippedNotFailedAndHasNoActiveVersion() {
        long ingest = versions.begin("quote.empty", "test:empty", null);
        versions.skipped(ingest, "source table empty");
        var row = db.db().query("SELECT status, error FROM cloud_data_ingest WHERE ingest_id = ?",
                ingest).one(com.jujin.freeway.db.Row.class).orElseThrow();
        assertEquals("SKIPPED", row.asString("status"));
        assertTrue(row.asString("error").contains("empty"));
        assertTrue(versions.active("quote.empty").isEmpty());
    }

    @Test
    void activePointerMustReferenceAnExistingIngest() {
        assertThrows(RuntimeException.class, () ->
            versions.promote("quote.invalid", 9_999_999_999L, "bad"));
    }

    @Test
    void promoteValidatesDatasetStatusAndIdentityAndRejectsStaleBatch() {
        String dataset = "test.promote.guard." + System.nanoTime();
        String other = dataset + ".other";
        String liveDataset = dataset + ".live";
        try {
            long failed = versions.begin(dataset, "test:a", null);
            versions.failed(failed, "boom");
            assertThrows(RuntimeException.class, () ->
                versions.promote(dataset, failed, "v1"), "FAILED ingest 不能 promote");
            long skipped = versions.begin(dataset, "test:skipped", null);
            versions.skipped(skipped, "empty");
            assertThrows(RuntimeException.class, () ->
                versions.promote(dataset, skipped, "v1"), "SKIPPED ingest 不能 promote");
            long foreign = versions.begin(other, "test:foreign", null);
            assertThrows(RuntimeException.class, () ->
                versions.promote(dataset, foreign, "v1"), "不同 dataset 的 ingest 不能 promote");

            long b = versions.begin(dataset, "test:b", null);
            versions.loaded(b, 1, "2026-01-01", "2026-01-01");
            long c = versions.begin(dataset, "test:c", null);
            versions.loaded(c, 1, "2026-01-02", "2026-01-02");
            assertThrows(IllegalArgumentException.class, () ->
                versions.promote(dataset, b, "live"), "保留版本名 live 不能用于批次 promote");
            versions.promote(dataset, b, "v2");
            versions.promote(dataset, c, "v3");
            assertEquals(c, versions.active(dataset).orElseThrow().ingestId());
            String bStatus = db.db().query("SELECT status FROM cloud_data_ingest "
                    + "WHERE ingest_id = ?", b).one(com.jujin.freeway.db.Row.class)
                .map(r -> r.asString("status")).orElse(null);
            assertEquals("SUPERSEDED", bStatus, "被替换的旧 active 应降级为 SUPERSEDED");

            // b 早于 c 开始却晚到 promote：必须拒绝，active 仍为 c
            assertThrows(RuntimeException.class, () ->
                versions.promote(dataset, b, "v-stale"));
            assertEquals(c, versions.active(dataset).orElseThrow().ingestId());

            // live ingest 与批次版本身份隔离：批次 promote 不能接管 live ingest 行
            long live = versions.ensureLiveIngest(liveDataset, "live:test-guard").ingestId();
            assertEquals("live", versions.active(liveDataset).orElseThrow().dataVersion());
            assertThrows(RuntimeException.class, () ->
                versions.promote(liveDataset, live, "v-live"),
                "live ingest 不能通过批次 promote 发布");
        } finally {
            db.db().execute("DELETE FROM cloud_data_version WHERE dataset IN (?, ?, ?)",
                dataset, other, liveDataset);
            db.db().execute("DELETE FROM cloud_data_ingest WHERE dataset IN (?, ?, ?)",
                dataset, other, liveDataset);
        }
    }

}
