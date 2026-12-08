package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.market.CloudFactorCatalog;
import com.jujin.agent.cloud.store.market.PostgresFactorStore;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.storage.contract.FactorCompactCodec;
import com.jujin.agent.storage.port.FactorCaliber;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FactorSqliteImporterTest {

    @TempDir
    Path temp;

    private CloudDatabase db;
    private CloudDataVersionStore versions;
    private CloudFactorCatalog catalog;
    private FactorSqliteImporter importer;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
        catalog = new CloudFactorCatalog(db);
        importer = new FactorSqliteImporter(db, versions, catalog);
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DELETE FROM cloud_data_version WHERE dataset IN (?, ?)",
                PostgresFactorStore.FACTOR_DATASET, PostgresFactorStore.TECH_DATASET);
            db.db().execute("DELETE FROM cloud_data_ingest WHERE source LIKE 'factor.db:%'");
            db.db().execute("DELETE FROM cloud_factor_v2");
            db.db().execute("DELETE FROM cloud_tech_v2");
            db.db().execute("DELETE FROM cloud_factor_key");
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void importsCompactFactorAndTechPayloadsAndReadsThem() throws Exception {
        Path source = temp.resolve("factor.db");
        var date = LocalDate.parse("2026-11-03");
        byte[] factorPayload = FactorCompactCodec.encode(Map.of(1, 1.5, 2, 2.5));
        byte[] techPayload = FactorCompactCodec.encode(Map.of(1, 66.0));
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + source);
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE app_meta (k TEXT PRIMARY KEY, v TEXT)");
            stmt.execute("INSERT INTO app_meta VALUES ('caliber:factors','"
                + FactorCaliber.CURRENT.replace("'", "''") + "')");
            stmt.execute("CREATE TABLE factor_key_catalog (kind TEXT, id INTEGER, name TEXT, "
                + "PRIMARY KEY(kind,id), UNIQUE(kind,name))");
            stmt.execute("INSERT INTO factor_key_catalog VALUES ('factor',1,'MOMENTUM')");
            stmt.execute("INSERT INTO factor_key_catalog VALUES ('factor',2,'VALUE')");
            stmt.execute("INSERT INTO factor_key_catalog VALUES ('tech',1,'RSI')");
            stmt.execute("CREATE TABLE precomputed_factors_v2 (code TEXT, as_of TEXT, "
                + "format_version INTEGER, payload BLOB, available_count INTEGER, factor_count INTEGER, "
                + "computed_at TEXT, PRIMARY KEY(code,as_of))");
            stmt.execute("CREATE TABLE tech_indicators_v2 (code TEXT, as_of TEXT, "
                + "format_version INTEGER, payload BLOB, computed_at TEXT, PRIMARY KEY(code,as_of))");
            try (var ps = conn.prepareStatement("INSERT INTO precomputed_factors_v2 VALUES (?,?,?,?,?,?,?)")) {
                ps.setString(1, "600519");
                ps.setString(2, date.toString());
                ps.setInt(3, FactorCompactCodec.FORMAT_VERSION);
                ps.setBytes(4, factorPayload);
                ps.setInt(5, 2);
                ps.setInt(6, 2);
                ps.setString(7, "now");
                ps.executeUpdate();
            }
            try (var ps = conn.prepareStatement("INSERT INTO tech_indicators_v2 VALUES (?,?,?,?,?)")) {
                ps.setString(1, "600519");
                ps.setString(2, date.toString());
                ps.setInt(3, FactorCompactCodec.FORMAT_VERSION);
                ps.setBytes(4, techPayload);
                ps.setString(5, "now");
                ps.executeUpdate();
            }
        }

        var results = importer.importAndPromote(source, "test-factor-v1");
        assertEquals(2, results.size());

        var store = new PostgresFactorStore(db, versions, catalog);
        assertEquals(1.5, store.getFactors("600519", date).get("MOMENTUM"));
        assertEquals(2.5, store.getAllFactorsForDate(date).get("600519").get("VALUE"));
        assertEquals(66.0, store.getAllTechForDate(date).get("600519").get("RSI"));
        assertEquals(date, store.latestAvailableDate().orElseThrow());
        assertEquals(1, store.availableDates().size());
        assertEquals(1, store.totalFactorCount());
    }
}
