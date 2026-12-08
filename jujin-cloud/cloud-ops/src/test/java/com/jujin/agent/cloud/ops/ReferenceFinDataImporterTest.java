package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.market.CloudDatasets;
import com.jujin.agent.cloud.store.market.PostgresFundamentalStore;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ReferenceFinDataImporterTest {

    @TempDir
    Path temp;

    private CloudDatabase db;
    private CloudDataVersionStore versions;
    private ReferenceFinDataImporter importer;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
        importer = new ReferenceFinDataImporter(db, versions);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void importsSqliteFinDataIntoTypedStagingAndPromotes() throws Exception {
        Path source = temp.resolve("reference.db");
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + source);
             var stmt = conn.createStatement()) {
            stmt.execute("""
                CREATE TABLE fin_data (
                    code TEXT, report_date TEXT, announce_date TEXT,
                    revenue REAL, net_profit REAL, roe REAL, eps REAL, bps REAL,
                    gross_margin REAL, net_margin REAL, debt_ratio REAL, current_ratio REAL,
                    revenue_yoy REAL, profit_yoy REAL, op_cf_ps REAL,
                    total_assets REAL, total_equity REAL,
                    PRIMARY KEY(code, report_date)
                )
                """);
            stmt.execute("INSERT INTO fin_data VALUES "
                + "('600519','2024-12-31','2025-03-18',100,50,30,10,20,60,40,20,2,10,12,8,500,300)");
            stmt.execute("INSERT INTO fin_data VALUES "
                + "('000001','2024-09-30','2024-10-25',80,30,20,5,15,50,30,18,1.5,6,8,4,400,220)");
        }

        var result = importer.importAndPromote(source, "test-fin-v1");

        assertEquals(2, result.rowCount());
        var active = versions.active(CloudDatasets.FIN_DATA).orElseThrow();
        assertEquals("test-fin-v1", active.dataVersion());
        var reader = new PostgresFundamentalStore(db, versions);
        var rows = reader.queryHistory("600519", LocalDate.parse("2025-04-01"), 90, 8);
        assertEquals(1, rows.size());
        assertTrue(rows.getFirst().contains("\"reportDate\":\"2024-12-31\""), rows.getFirst());
        assertTrue(rows.getFirst().contains("\"roe\":30.0"), rows.getFirst());

        db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?",
            CloudDatasets.FIN_DATA);
        db.db().execute("DELETE FROM cloud_fin_data WHERE ingest_id = ?", result.ingestId());
        db.db().execute("DELETE FROM cloud_data_ingest WHERE ingest_id = ?", result.ingestId());
    }
}
