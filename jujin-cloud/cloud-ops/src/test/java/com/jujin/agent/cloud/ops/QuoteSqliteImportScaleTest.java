package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.market.CloudDatasets;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 可配置行数的 MySQL/SQLite → PostgreSQL 导入压测；默认跳过。 */
class QuoteSqliteImportScaleTest {

    @TempDir
    Path temp;

    private CloudDatabase db;
    private int rows;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        rows = Integer.getInteger("jujin.scale.test.rows", 0);
        assumeTrue(rows > 0, "设置 -Djujin.scale.test.rows=N 才运行规模导入测试");
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        db.db().execute("DELETE FROM cloud_bars WHERE code LIKE 'SCALE%'");
        db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?",
            CloudDatasets.BARS);
        db.db().execute("DELETE FROM cloud_data_ingest WHERE dataset = ?",
            CloudDatasets.BARS);
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DELETE FROM cloud_bars WHERE code LIKE 'SCALE%'");
            db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?",
                CloudDatasets.BARS);
            db.db().execute("DELETE FROM cloud_data_ingest WHERE dataset = ?",
                CloudDatasets.BARS);
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void importsConfiguredRowCountAndReportsThroughput() throws Exception {
        var source = temp.resolve("scale-quote.db");
        var base = LocalDate.of(2016, 1, 1);
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + source)) {
            conn.setAutoCommit(false);
            try (var ddl = conn.createStatement()) {
                ddl.execute("CREATE TABLE bars (code TEXT, period TEXT, is_index INTEGER, d INTEGER, "
                    + "o REAL, h REAL, l REAL, c REAL, v INTEGER, amt REAL, "
                    + "PRIMARY KEY(code,period,is_index,d))");
            }
            try (var stmt = conn.prepareStatement(
                    "INSERT INTO bars VALUES (?, 'D', 0, ?, 10, 11, 9, 10, 100, 1000)")) {
                for (int i = 0; i < rows; i++) {
                    String code = String.format("SCALE%06d", i / 2520);
                    stmt.setString(1, code);
                    stmt.setLong(2, base.plusDays(i % 2520).toEpochDay());
                    stmt.addBatch();
                    if ((i + 1) % 10_000 == 0) stmt.executeBatch();
                }
                stmt.executeBatch();
            }
            conn.commit();
        }

        long started = System.nanoTime();
        var results = new QuoteSqliteImporter(db,
            new CloudDataVersionStore(db)).importAndPromote(source, "scale-test");
        long elapsedMs = Math.max(1, (System.nanoTime() - started) / 1_000_000);
        assertEquals(1, results.size());
        assertEquals(rows, results.get(0).rowCount());
        assertEquals(rows, db.db().query(
                "SELECT COUNT(*) AS n FROM cloud_bars WHERE code LIKE 'SCALE%'")
            .one(Row.class).orElseThrow().asLong("n"));
        System.out.printf("SCALE quote import: rows=%d elapsedMs=%d rowsPerSec=%.1f%n",
            rows, elapsedMs, rows * 1000.0 / elapsedMs);
    }
}
