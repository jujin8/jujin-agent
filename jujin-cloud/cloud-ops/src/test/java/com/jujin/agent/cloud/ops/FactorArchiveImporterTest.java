package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.market.CloudFactorCatalog;
import com.jujin.agent.cloud.store.market.PostgresFactorStore;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.storage.contract.FactorArchiveManifest;
import com.jujin.agent.storage.contract.FactorCompactCodec;
import com.jujin.agent.storage.port.FactorCaliber;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FactorArchiveImporterTest {

    @TempDir
    Path temp;

    private CloudDatabase db;
    private CloudDataVersionStore versions;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
        db.db().execute("DELETE FROM cloud_data_version WHERE dataset LIKE 'factor.%'");
        db.db().execute("DELETE FROM cloud_factor");
        db.db().execute("DELETE FROM cloud_tech");
        db.db().execute("DELETE FROM cloud_factor_v2");
        db.db().execute("DELETE FROM cloud_tech_v2");
        db.db().execute("DELETE FROM cloud_factor_key");
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DELETE FROM cloud_data_version WHERE dataset LIKE 'factor.archive.%'");
            db.db().execute("DELETE FROM cloud_data_ingest WHERE dataset LIKE 'factor.archive.%'");
            db.db().execute("DELETE FROM cloud_factor_v2");
            db.db().execute("DELETE FROM cloud_tech_v2");
            db.db().execute("DELETE FROM cloud_factor_key");
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void importsArchivePartitionAndReaderRoutesByYear() throws Exception {
        var archive = temp.resolve("factor-archive");
        Files.createDirectories(archive);
        var file = archive.resolve("factor-2020.db");
        byte[] factorPayload = FactorCompactCodec.encode(Map.of(1, 12.5));
        byte[] techPayload = FactorCompactCodec.encode(Map.of(1, 55.0));
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file);
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE factor_key_catalog (kind TEXT, id INTEGER, name TEXT, "
                + "PRIMARY KEY(kind,id), UNIQUE(kind,name))");
            stmt.execute("INSERT INTO factor_key_catalog VALUES ('factor',1,'MOMENTUM')");
            stmt.execute("INSERT INTO factor_key_catalog VALUES ('tech',1,'RSI')");
            stmt.execute("CREATE TABLE precomputed_factors_v2 (code TEXT, as_of TEXT, "
                + "format_version INTEGER, payload BLOB, available_count INTEGER, factor_count INTEGER, "
                + "computed_at TEXT, PRIMARY KEY(code,as_of))");
            stmt.execute("CREATE TABLE tech_indicators_v2 (code TEXT, as_of TEXT, "
                + "format_version INTEGER, payload BLOB, computed_at TEXT, PRIMARY KEY(code,as_of))");
            try (var ps = conn.prepareStatement("INSERT INTO precomputed_factors_v2 VALUES (?,?,?,?,?,?,?)")) {
                ps.setString(1, "600519");
                ps.setString(2, "2020-01-02");
                ps.setInt(3, FactorCompactCodec.FORMAT_VERSION);
                ps.setBytes(4, factorPayload);
                ps.setInt(5, 1);
                ps.setInt(6, 1);
                ps.setString(7, "now");
                ps.executeUpdate();
            }
            try (var ps = conn.prepareStatement("INSERT INTO tech_indicators_v2 VALUES (?,?,?,?,?)")) {
                ps.setString(1, "600519");
                ps.setString(2, "2020-01-02");
                ps.setInt(3, FactorCompactCodec.FORMAT_VERSION);
                ps.setBytes(4, techPayload);
                ps.setString(5, "now");
                ps.executeUpdate();
            }
        }
        long size = Files.size(file);
        long mtime = Files.getLastModifiedTime(file).toMillis();
        var partition = new FactorArchiveManifest.Partition(2020, "factor-2020.db", 1, 1,
            "2020-01-02", "2020-01-02", FactorCompactCodec.FORMAT_VERSION, "now", size, mtime);
        new FactorArchiveManifest(FactorArchiveManifest.VERSION, FactorCaliber.CURRENT, 2,
            List.of(2020), List.of(partition), "now").writeAtomic(archive.resolve("manifest.json"));

        var results = new FactorArchiveImporter(db, versions).importAndPromote(archive, "test");
        assertEquals(1, results.size());
        assertEquals("factor.archive.2020", results.getFirst().dataset());

        var catalog = new CloudFactorCatalog(db);
        var store = new PostgresFactorStore(db, versions, catalog);
        assertEquals(12.5, store.getFactors("600519", LocalDate.parse("2020-01-02"))
            .get("MOMENTUM"));
        assertEquals(55.0, store.getAllTechForDate(LocalDate.parse("2020-01-02"))
            .get("600519").get("RSI"));
        assertTrue(store.availableDates().contains(LocalDate.parse("2020-01-02")));
        assertEquals(1, store.totalFactorCount());
    }

    /** 空归档分区不是失败：记 SKIPPED，不产生 active version、不抛异常。 */
    @Test
    void emptyArchivePartitionIsSkippedNotFailed() throws Exception {
        var archive = temp.resolve("factor-archive-empty");
        Files.createDirectories(archive);
        var file = archive.resolve("factor-2021.db");
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file);
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE factor_key_catalog (kind TEXT, id INTEGER, name TEXT, "
                + "PRIMARY KEY(kind,id), UNIQUE(kind,name))");
            stmt.execute("CREATE TABLE precomputed_factors_v2 (code TEXT, as_of TEXT, "
                + "format_version INTEGER, payload BLOB, available_count INTEGER, factor_count INTEGER, "
                + "computed_at TEXT, PRIMARY KEY(code,as_of))");
        }
        long size = Files.size(file);
        long mtime = Files.getLastModifiedTime(file).toMillis();
        var partition = new FactorArchiveManifest.Partition(2021, file.getFileName().toString(),
            0, 0, null, null, FactorCompactCodec.FORMAT_VERSION, "now", size, mtime);
        new FactorArchiveManifest(FactorArchiveManifest.VERSION, FactorCaliber.CURRENT, 2,
            List.of(2021), List.of(partition), "now")
            .writeAtomic(archive.resolve("manifest.json"));

        var importer = new FactorArchiveImporter(db, versions);
        var results = importer.importAndPromote(archive, "it-empty");
        assertEquals(1, results.size());
        assertEquals(0, results.get(0).rowCount());
        var status = db.db().query("SELECT status FROM cloud_data_ingest WHERE ingest_id = ?",
            results.get(0).ingestId()).one(String.class).orElse(null);
        assertEquals("SKIPPED", status);
        assertTrue(versions.active(PostgresFactorStore.ARCHIVE_PREFIX + 2021).isEmpty(),
            "空分区不应被 promote 成 active");
    }
}
