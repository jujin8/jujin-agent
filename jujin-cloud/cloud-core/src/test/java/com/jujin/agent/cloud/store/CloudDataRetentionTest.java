package com.jujin.agent.cloud.store;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class CloudDataRetentionTest {

    private CloudDatabase db;
    private CloudDataVersionStore versions;
    private CloudDataRetention retention;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
        retention = new CloudDataRetention(db, versions);
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ? OR dataset LIKE 'factor.archive.%'",
                ReferencePayloadImporter.NEWS);
            db.db().execute("DELETE FROM cloud_data_ingest WHERE dataset = ? OR dataset LIKE 'factor.archive.%'",
                ReferencePayloadImporter.NEWS);
            db.db().execute("DELETE FROM cloud_news");
            db.db().execute("DELETE FROM cloud_factor_v2");
            db.db().execute("DELETE FROM cloud_tech_v2");
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void keepsActiveAndConfiguredRecentVersions() {
        long old = versions.begin(ReferencePayloadImporter.NEWS, "test:old", null);
        versions.loaded(old, 1, "2026-01-01", "2026-01-01");
        insertNews(old, "old");
        long active = versions.begin(ReferencePayloadImporter.NEWS, "test:active", null);
        versions.loaded(active, 1, "2026-02-01", "2026-02-01");
        insertNews(active, "active");
        versions.promote(ReferencePayloadImporter.NEWS, active, "v2");

        assertEquals(1, retention.cleanup(1));
        assertEquals(0, count("cloud_news", old));
        assertEquals(1, count("cloud_news", active));
        assertEquals(1, db.db().query("SELECT COUNT(*) AS n FROM cloud_data_ingest WHERE dataset = ?",
                ReferencePayloadImporter.NEWS)
            .one(com.jujin.freeway.db.Row.class).orElseThrow().asLong("n"));
    }

    @Test
    void dryRunReportsWithoutDeleting() {
        long old = versions.begin(ReferencePayloadImporter.NEWS, "test:dry-old", null);
        versions.loaded(old, 1, "2026-01-01", "2026-01-01");
        insertNews(old, "old");
        long active = versions.begin(ReferencePayloadImporter.NEWS, "test:dry-active", null);
        versions.loaded(active, 1, "2026-02-01", "2026-02-01");
        insertNews(active, "active");
        versions.promote(ReferencePayloadImporter.NEWS, active, "v2");

        var result = retention.cleanup(1, true);
        assertEquals(1, result.removedIngests());
        assertEquals(1, result.removedRows());
        assertEquals(1, count("cloud_news", old));
        assertEquals(1, count("cloud_news", active));
    }

    @Test
    void cleansDynamicFactorArchiveDatasetWithTwoTables() {
        String dataset = PostgresFactorStore.ARCHIVE_PREFIX + "2020";
        long old = versions.begin(dataset, "test:archive-old", null);
        versions.loaded(old, 2, "2020-01-01", "2020-12-31");
        insertArchive(old);
        long active = versions.begin(dataset, "test:archive-active", null);
        versions.loaded(active, 2, "2020-01-01", "2020-12-31");
        insertArchive(active);
        versions.promote(dataset, active, "archive-v2");

        assertEquals(1, retention.cleanup(1));
        assertEquals(0, count("cloud_factor_v2", old));
        assertEquals(0, count("cloud_tech_v2", old));
        assertEquals(1, count("cloud_factor_v2", active));
        assertEquals(1, count("cloud_tech_v2", active));
    }

    private void insertArchive(long ingestId) {
        db.db().execute("INSERT INTO cloud_factor_v2(code, as_of, format_version, payload, "
                + "available_count, factor_count, ingest_id) VALUES ('600519', '2020-01-02', 1, ?, 1, 1, ?)",
            new byte[]{1, 2, 3}, ingestId);
        db.db().execute("INSERT INTO cloud_tech_v2(code, as_of, format_version, payload, ingest_id) "
                + "VALUES ('600519', '2020-01-02', 1, ?, ?)", new byte[]{1, 2, 3}, ingestId);
    }

    @Test
    void perDatasetOverrideKeepsMoreVersions() {
        long one = versions.begin(ReferencePayloadImporter.NEWS, "test:o1", null);
        versions.loaded(one, 1, "2026-01-01", "2026-01-01");
        insertNews(one, "o1");
        long two = versions.begin(ReferencePayloadImporter.NEWS, "test:o2", null);
        versions.loaded(two, 1, "2026-02-01", "2026-02-01");
        insertNews(two, "o2");
        long active = versions.begin(ReferencePayloadImporter.NEWS, "test:o3", null);
        versions.loaded(active, 1, "2026-03-01", "2026-03-01");
        insertNews(active, "o3");
        versions.promote(ReferencePayloadImporter.NEWS, active, "v3");

        var result = retention.cleanup(1,
            java.util.Map.of(ReferencePayloadImporter.NEWS, 2), true);
        assertEquals(1, result.removedIngests());
        assertEquals(1, result.removedRows());
    }

    private void insertNews(long ingestId, String id) {
        db.db().execute("INSERT INTO cloud_news(code, as_of, id, payload, ingest_id) "
                + "VALUES ('600519', ?, ?, '{}', ?)",
            LocalDate.parse("2026-01-01"), id, ingestId);
    }

    private long count(String table, long ingestId) {
        return db.db().query("SELECT COUNT(*) AS n FROM " + table + " WHERE ingest_id = ?", ingestId)
            .one(com.jujin.freeway.db.Row.class).orElseThrow().asLong("n");
    }
}
