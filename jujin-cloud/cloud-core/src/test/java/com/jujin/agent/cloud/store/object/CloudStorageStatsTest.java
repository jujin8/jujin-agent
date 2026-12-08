package com.jujin.agent.cloud.store.object;

import com.jujin.agent.cloud.store.market.CloudDatasets;

import com.jujin.agent.cloud.store.market.CloudDataVersionStore;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class CloudStorageStatsTest {

    private CloudDatabase db;
    private CloudDataVersionStore versions;
    private CloudStorageStats stats;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
        stats = new CloudStorageStats(db, versions);
        db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?",
            CloudDatasets.NEWS);
        db.db().execute("DELETE FROM cloud_data_ingest WHERE dataset = ?",
            CloudDatasets.NEWS);
        db.db().execute("DELETE FROM cloud_news");
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?",
                CloudDatasets.NEWS);
            db.db().execute("DELETE FROM cloud_data_ingest WHERE dataset = ?",
                CloudDatasets.NEWS);
            db.db().execute("DELETE FROM cloud_news");
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void reportsObjectsAboveCurrentLimit() {
        String bucket = "stats-big-" + java.util.UUID.randomUUID();
        db.db().execute("INSERT INTO cloud_object(bucket, object_key, content, content_type, "
                + "size_bytes, updated_at) VALUES (?, 'live.bin', ?, '', 5, CURRENT_TIMESTAMP)",
            bucket, new byte[5]);
        db.db().execute("INSERT INTO cloud_object_archive(bucket, object_key, content, "
                + "content_type, size_bytes, updated_at, archived_at) "
                + "VALUES (?, 'archive.bin', ?, '', 5, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
            bucket, new byte[5]);
        var small = new CloudStorageStats(db, versions, null, 4);
        var snapshot = small.snapshot();
        assertTrue(snapshot.objectOversized() >= 1);
        assertTrue(snapshot.objectArchiveOversized() >= 1);
    }

    @Test
    void countsLiveAndArchiveObjectTotals() {
        var before = stats.snapshot();
        String bucket = "stats-" + java.util.UUID.randomUUID();
        db.db().execute("INSERT INTO cloud_object_archive(bucket, object_key, content, "
                + "content_type, size_bytes, updated_at, archived_at) "
                + "VALUES (?, 'x.json', ?, 'application/json', 1, CURRENT_TIMESTAMP, "
                + "CURRENT_TIMESTAMP)", bucket, new byte[]{1});
        db.db().execute("INSERT INTO cloud_object(bucket, object_key, content, content_type, "
                + "size_bytes, updated_at) VALUES (?, 'live.json', ?, 'application/json', 1, "
                + "CURRENT_TIMESTAMP)", bucket, new byte[]{1});
        var after = stats.snapshot();
        assertEquals(before.objectArchiveCount() + 1, after.objectArchiveCount());
        assertTrue(after.objectArchiveBytes() >= before.objectArchiveBytes() + 1);
        assertEquals(after.objectCount() + after.objectArchiveCount(), after.objectTotalCount());
        assertEquals(after.objectBytes() + after.objectArchiveBytes(), after.objectTotalBytes());
        assertTrue(after.objectStoredBytes() >= 0);
        assertTrue(after.objectArchiveStoredBytes() >= 0);
        assertFalse(after.objectTypes().isEmpty());
    }

    @Test
    void reportsActiveRowsAndIngestCount() {
        long ingest = versions.begin(CloudDatasets.NEWS, "test:stats", null);
        db.db().execute("INSERT INTO cloud_news(code, as_of, id, payload, ingest_id) "
            + "VALUES ('600519', ?, 'n1', '{}', ?)", LocalDate.parse("2026-01-01"), ingest);
        versions.loaded(ingest, 1, "2026-01-01", "2026-01-01");
        versions.promote(CloudDatasets.NEWS, ingest, "v1");

        var snapshot = stats.snapshot();
        var news = snapshot.datasets().stream()
            .filter(d -> d.dataset().equals(CloudDatasets.NEWS))
            .findFirst().orElseThrow();
        assertEquals(1, news.activeRows());
        assertEquals(1, news.totalRows());
        assertEquals(1, news.ingestCount());
        assertEquals("v1", news.dataVersion());
    }
}
