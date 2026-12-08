package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.storage.model.FinIndicator;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PostgresFundamentalStoreWriteTest {

    private static final String DATASET = "reference.fin_data";
    private CloudDatabase db;
    private CloudDataVersionStore versions;
    private PostgresFundamentalStore store;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
        store = new PostgresFundamentalStore(db, versions);
        cleanup();
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            cleanup();
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void appendsToLiveIngestAndPatchesLatestRow() {
        store.append("600519", List.of(new FinIndicator(
            "2025-12-31", "2026-04-20", "annual", 100.0, 10.0, 50.0, 8.0,
            40.0, 20.0, 12.0, 8.0, 3.0, 20.0, 30.0, 1.5, 2.0, 500.0, 300.0)));
        var rows = store.queryHistory("600519", LocalDate.of(2026, 5, 1), 0, 4);
        assertEquals(1, rows.size());
        assertTrue(rows.get(0).contains("\"revenue\":100"));
        assertTrue(versions.active(DATASET).isPresent());

        store.patchLatest("600519", Map.of("roe", 15.5));
        assertTrue(store.queryHistory("600519", LocalDate.of(2026, 5, 1), 0, 4)
            .get(0).contains("\"roe\":15.5"));
    }

    private void cleanup() {
        db.db().execute("DELETE FROM cloud_fin_data WHERE code = '600519'");
        db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?", DATASET);
        db.db().execute("DELETE FROM cloud_data_ingest WHERE dataset = ?", DATASET);
    }
}
