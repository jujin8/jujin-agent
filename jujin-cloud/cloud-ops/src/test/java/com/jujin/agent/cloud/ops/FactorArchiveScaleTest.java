package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.storage.contract.FactorArchiveManifest;
import com.jujin.agent.storage.contract.FactorCompactCodec;
import com.jujin.agent.storage.port.FactorCaliber;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.db.Row;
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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 可配置行数的 factor archive 导入压测；默认跳过。 */
class FactorArchiveScaleTest {

    @TempDir
    Path temp;

    private CloudDatabase db;
    private int rows;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        rows = Integer.getInteger("jujin.scale.factor.rows", 0);
        assumeTrue(rows > 0, "设置 -Djujin.scale.factor.rows=N 才运行 factor archive 压测");
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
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
    void importsConfiguredFactorRowsAndReportsThroughput() throws Exception {
        Path archive = temp.resolve("factor-archive");
        Files.createDirectories(archive);
        Path file = archive.resolve("factor-2020.db");
        byte[] payload = FactorCompactCodec.encode(Map.of(1, 12.5));
        LocalDate base = LocalDate.of(2020, 1, 1);
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file)) {
            conn.setAutoCommit(false);
            try (var ddl = conn.createStatement()) {
                ddl.execute("CREATE TABLE factor_key_catalog (kind TEXT, id INTEGER, name TEXT, "
                    + "PRIMARY KEY(kind,id), UNIQUE(kind,name))");
                ddl.execute("INSERT INTO factor_key_catalog VALUES ('factor',1,'MOMENTUM')");
                ddl.execute("CREATE TABLE precomputed_factors_v2 (code TEXT, as_of TEXT, "
                    + "format_version INTEGER, payload BLOB, available_count INTEGER, factor_count INTEGER, "
                    + "computed_at TEXT, PRIMARY KEY(code,as_of))");
            }
            try (var ps = conn.prepareStatement(
                "INSERT INTO precomputed_factors_v2 VALUES (?,?,?,?,?,?,?)")) {
                for (int i = 0; i < rows; i++) {
                    String code = String.format("SCALE%06d", i / 250);
                    ps.setString(1, code);
                    ps.setString(2, base.plusDays(i % 250).toString());
                    ps.setInt(3, FactorCompactCodec.FORMAT_VERSION);
                    ps.setBytes(4, payload);
                    ps.setInt(5, 1);
                    ps.setInt(6, 1);
                    ps.setString(7, "now");
                    ps.addBatch();
                    if ((i + 1) % 10_000 == 0) ps.executeBatch();
                }
                ps.executeBatch();
            }
            conn.commit();
        }
        long size = Files.size(file);
        long mtime = Files.getLastModifiedTime(file).toMillis();
        String min = base.toString();
        String max = base.plusDays(249).toString();
        var partition = new FactorArchiveManifest.Partition(2020, file.getFileName().toString(),
            rows, 1, min, max, FactorCompactCodec.FORMAT_VERSION, "now", size, mtime);
        new FactorArchiveManifest(FactorArchiveManifest.VERSION, FactorCaliber.CURRENT, 1,
            List.of(2020), List.of(partition), "now").writeAtomic(archive.resolve("manifest.json"));

        long started = System.nanoTime();
        var results = new FactorArchiveImporter(db, new CloudDataVersionStore(db))
            .importAndPromote(archive, "scale-test");
        long elapsedMs = Math.max(1, (System.nanoTime() - started) / 1_000_000);
        assertEquals(1, results.size());
        assertEquals(rows, results.getFirst().rowCount());
        assertEquals(rows, db.db().query(
                "SELECT COUNT(*) AS n FROM cloud_factor_v2 WHERE code LIKE 'SCALE%'")
            .one(Row.class).orElseThrow().asLong("n"));
        System.out.printf("SCALE factor archive import: rows=%d elapsedMs=%d rowsPerSec=%.1f%n",
            rows, elapsedMs, rows * 1000.0 / elapsedMs);
    }

    private void cleanup() {
        db.db().execute("DELETE FROM cloud_factor_v2 WHERE code LIKE 'SCALE%'");
        db.db().execute("DELETE FROM cloud_factor_key WHERE name = 'MOMENTUM'");
        db.db().execute("DELETE FROM cloud_data_version WHERE dataset = 'factor.archive.2020'");
        db.db().execute("DELETE FROM cloud_data_ingest WHERE dataset = 'factor.archive.2020'");
    }
}
