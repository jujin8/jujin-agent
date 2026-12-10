package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.market.CloudDatasets;
import com.jujin.agent.cloud.store.market.PostgresKlineStore;
import com.jujin.agent.cloud.store.market.AdjFactorPointCache;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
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

import static org.junit.jupiter.api.Assertions.*;

class QuoteSqliteImporterTest {

    @TempDir
    Path temp;

    private CloudDatabase db;
    private CloudDataVersionStore versions;
    private QuoteSqliteImporter importer;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
        importer = new QuoteSqliteImporter(db, versions);
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            for (String dataset : new String[]{
                CloudDatasets.BARS, CloudDatasets.ADJ_FACTOR,
                CloudDatasets.DAILY_UNIVERSE}) {
                db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?", dataset);
            }
            db.db().execute("DELETE FROM cloud_data_ingest WHERE source LIKE 'quote.db:%'");
            db.db().execute("DELETE FROM cloud_bars");
            db.db().execute("DELETE FROM cloud_adj_factor");
            db.db().execute("DELETE FROM cloud_daily_universe");
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void normalizesIndexVolumeFromLegacySharesOrLotsMarker() throws Exception {
        LocalDate day = LocalDate.parse("2026-11-01");
        Path legacy = temp.resolve("legacy-quote.db");
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + legacy);
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE bars (code TEXT, period TEXT, is_index INTEGER, d INTEGER, "
                + "o REAL, h REAL, l REAL, c REAL, v INTEGER, amt REAL, PRIMARY KEY(code,period,is_index,d))");
            stmt.execute("INSERT INTO bars VALUES ('000001','D',1," + day.toEpochDay()
                + ",3000,3010,2990,3000,10000,123)");
        }
        importer.importAndPromote(legacy, "legacy-shares");
        var reader = new PostgresKlineStore(db, versions, new AdjFactorPointCache());
        var legacyBar = reader.queryIndex("000001", Market.CN, KlinePeriod.DAILY, day, day).getFirst();
        assertEquals(100L, legacyBar.volume(), "旧源指数 volume 是股，导入时须 ÷100");
        assertEquals(0, legacyBar.amount().signum(), "指数伪造成交额应清零");

        Path lots = temp.resolve("lots-quote.db");
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + lots);
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE bars (code TEXT, period TEXT, is_index INTEGER, d INTEGER, "
                + "o REAL, h REAL, l REAL, c REAL, v INTEGER, amt REAL, PRIMARY KEY(code,period,is_index,d))");
            stmt.execute("CREATE TABLE app_meta (k TEXT PRIMARY KEY, v TEXT)");
            stmt.execute("INSERT INTO app_meta VALUES ('volume_unit','lot')");
            stmt.execute("INSERT INTO bars VALUES ('000001','D',1," + day.toEpochDay()
                + ",3000,3010,2990,3000,10000,123)");
        }
        importer.importAndPromote(lots, "lots-source");
        var lotsBar = reader.queryIndex("000001", Market.CN, KlinePeriod.DAILY, day, day).getFirst();
        assertEquals(10_000L, lotsBar.volume(), "源库已标 lot 时不能再 ÷100");
        assertEquals(0, lotsBar.amount().signum());
    }

    @Test
    void importsBarsFactorsAndUniverseAndReadsWithAdjustment() throws Exception {
        Path source = temp.resolve("quote.db");
        LocalDate d1 = LocalDate.parse("2026-10-31");
        LocalDate d2 = LocalDate.parse("2026-11-01");
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + source);
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE bars (code TEXT, period TEXT, is_index INTEGER, d INTEGER, "
                + "o REAL, h REAL, l REAL, c REAL, v INTEGER, amt REAL, PRIMARY KEY(code,period,is_index,d))");
            stmt.execute("CREATE TABLE adj_factor (code TEXT, d INTEGER, factor REAL, PRIMARY KEY(code,d))");
            stmt.execute("CREATE TABLE daily_universe (code TEXT, as_of TEXT, is_st INTEGER, "
                + "tradeable INTEGER, liquid INTEGER, PRIMARY KEY(code,as_of))");
            stmt.execute("INSERT INTO bars VALUES ('600519','D',0," + d1.toEpochDay()
                + ",10,11,9,10,100,1000)");
            stmt.execute("INSERT INTO bars VALUES ('600519','D',0," + d2.toEpochDay()
                + ",11,12,10,11,200,2000)");
            stmt.execute("INSERT INTO bars VALUES ('000001','D',1," + d2.toEpochDay()
                + ",3000,3010,2990,3000,10,100)");
            stmt.execute("INSERT INTO adj_factor VALUES ('600519'," + d1.toEpochDay() + ",1)");
            stmt.execute("INSERT INTO adj_factor VALUES ('600519'," + d2.toEpochDay() + ",2)");
            stmt.execute("INSERT INTO daily_universe VALUES ('600519','2026-11-01',0,1,1)");
        }

        var results = importer.importAndPromote(source, "test-quote-v1");
        assertEquals(3, results.size());

        var reader = new PostgresKlineStore(db, versions, new AdjFactorPointCache());
        var raw = reader.queryRaw("600519", Market.CN, KlinePeriod.DAILY, d1, d2);
        assertEquals(2, raw.size());
        assertEquals(10.0, raw.getFirst().close().doubleValue());
        var adjusted = reader.query("600519", Market.CN, KlinePeriod.DAILY, d1, d2);
        assertEquals(5.0, adjusted.getFirst().close().doubleValue());
        assertEquals(11.0, adjusted.getLast().close().doubleValue());
        assertEquals(1, reader.queryIndex("000001", Market.CN, KlinePeriod.DAILY, d1, d2).size());
        assertEquals(d2, reader.latestDate("600519", Market.CN, KlinePeriod.DAILY).orElseThrow());
        assertEquals(d1, reader.earliestDate("600519", Market.CN, KlinePeriod.DAILY).orElseThrow());
        assertEquals(2, reader.count("600519", Market.CN, KlinePeriod.DAILY));
        assertEquals(1, db.db().query("SELECT COUNT(*) AS n FROM cloud_daily_universe")
            .one(com.jujin.freeway.db.Row.class).orElseThrow().asLong("n"));
    }
}
