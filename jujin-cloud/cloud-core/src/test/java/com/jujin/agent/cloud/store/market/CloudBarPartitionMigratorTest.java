package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class CloudBarPartitionMigratorTest {

    private CloudDatabase db;
    private CloudBarPartitionMigrator migrator;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        migrator = new CloudBarPartitionMigrator(db);
        db.db().execute("DROP TABLE IF EXISTS cloud_bars_y2041");
        db.db().execute("DELETE FROM cloud_bars WHERE d >= '2041-01-01' AND d < '2042-01-01'");
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DROP TABLE IF EXISTS cloud_bars_y2041");
            db.db().execute("DELETE FROM cloud_bars WHERE d >= '2041-01-01' AND d < '2042-01-01'");
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void movesDefaultRowsIntoYearPartitionAtomically() {
        db.db().execute("INSERT INTO cloud_bars(code, market, period, is_index, d, o, h, l, c, v, amt, ingest_id) "
                + "VALUES ('600519','CN','D',0,?,10,11,9,10,100,1000,999)",
            LocalDate.parse("2041-02-03"));

        var dry = migrator.migrateYear(2041, true);
        assertEquals(1, dry.defaultRows());
        assertEquals(1, defaultCount(), "dry-run 不能移动行");

        var result = migrator.migrateYear(2041, false);
        assertEquals(1, result.migratedRows());
        assertEquals(0, defaultCount());
        assertEquals(1, db.db().query("SELECT COUNT(*) AS n FROM cloud_bars_y2041")
            .one(Row.class).orElseThrow().asLong("n"));
    }

    private long defaultCount() {
        return db.db().query("SELECT COUNT(*) AS n FROM cloud_bars_default "
                + "WHERE d >= '2041-01-01' AND d < '2042-01-01'")
            .one(Row.class).orElseThrow().asLong("n");
    }
}
