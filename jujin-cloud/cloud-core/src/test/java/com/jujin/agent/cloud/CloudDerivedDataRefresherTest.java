package com.jujin.agent.cloud;

import com.jujin.agent.cloud.store.AdjFactorPointCache;
import com.jujin.agent.cloud.store.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.PostgresKlineStore;
import com.jujin.agent.cloud.store.PostgresMarketSnapshotStore;
import com.jujin.agent.cloud.store.PostgresSectorStore;
import com.jujin.agent.cloud.store.QuoteSqliteImporter;
import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.agent.quant.precompute.MarketContextRebuilder;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class CloudDerivedDataRefresherTest {

    @TempDir Path data;
    private CloudDatabase db;
    private CloudDataVersionStore versions;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void rebuildUpdatesSnapshotForTheRequestedDate() {
        LocalDate date = LocalDate.of(2026, 12, 4);
        long bars = versions.begin(QuoteSqliteImporter.BARS, "test:derived", null);
        db.db().execute("INSERT INTO cloud_bars(code,market,period,is_index,d,o,h,l,c,v,amt,ingest_id) "
                + "VALUES ('600519','CN','D',0,?,1489.88,1518.51,1472.8,1513,57515,865815.1399,?)",
            date, bars);
        versions.loaded(bars, 1, date.toString(), date.toString());
        versions.promote(QuoteSqliteImporter.BARS, bars, "v1");

        long universe = versions.begin(QuoteSqliteImporter.DAILY_UNIVERSE, "test:derived", null);
        db.db().execute("INSERT INTO cloud_daily_universe(code,market,as_of,is_st,tradeable,liquid,"
                + "ingest_id) VALUES ('600519','CN',?,0,1,1,?)", date, universe);
        versions.loaded(universe, 1, date.toString(), date.toString());
        versions.promote(QuoteSqliteImporter.DAILY_UNIVERSE, universe, "v1");

        var market = new PostgresMarketSnapshotStore(db);
        var catalog = new CloudStockCatalog(db, versions);
        var sectors = new PostgresSectorStore(db, versions);
        var heat = new SectorHeatService(data, catalog, sectors);
        var context = new MarketContextRebuilder(
            new PostgresKlineStore(db, versions, new AdjFactorPointCache()), market, heat);
        var refresher = new CloudDerivedDataRefresher(db, versions, market, context);
        refresher.rebuild(date, date);

        assertEquals(1, db.db().query("SELECT COUNT(*) AS n FROM cloud_snapshot WHERE as_of = ?",
            date).one(com.jujin.freeway.db.Row.class).orElseThrow().asInt("n"));
    }
}
