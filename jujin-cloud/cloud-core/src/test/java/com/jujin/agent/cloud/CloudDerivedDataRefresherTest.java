package com.jujin.agent.cloud;

import com.jujin.agent.cloud.store.market.CloudDatasets;

import com.jujin.agent.cloud.adapter.market.CloudDerivedDataRefresher;
import com.jujin.agent.cloud.adapter.market.CloudStockCatalog;


import com.jujin.agent.cloud.store.market.AdjFactorPointCache;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.PostgresKlineStore;
import com.jujin.agent.cloud.store.market.PostgresMarketSnapshotStore;
import com.jujin.agent.cloud.store.market.PostgresSectorStore;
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
        long bars = versions.begin(CloudDatasets.BARS, "test:derived", null);
        db.db().execute("INSERT INTO cloud_bars(code,market,period,is_index,d,o,h,l,c,v,amt,ingest_id) "
                + "VALUES ('600519','CN','D',0,?,1489.88,1518.51,1472.8,1513,57515,865815.1399,?)",
            date, bars);
        versions.loaded(bars, 1, date.toString(), date.toString());
        versions.promote(CloudDatasets.BARS, bars, "v1");

        long universe = versions.begin(CloudDatasets.DAILY_UNIVERSE, "test:derived", null);
        db.db().execute("INSERT INTO cloud_daily_universe(code,market,as_of,is_st,tradeable,liquid,"
                + "ingest_id) VALUES ('600519','CN',?,0,1,1,?)", date, universe);
        versions.loaded(universe, 1, date.toString(), date.toString());
        versions.promote(CloudDatasets.DAILY_UNIVERSE, universe, "v1");

        var market = new PostgresMarketSnapshotStore(db);
        var catalog = new CloudStockCatalog(db, versions);
        var sectors = new PostgresSectorStore(db, versions);
        var heat = new SectorHeatService(sectors, new com.jujin.agent.quant.factor.InMemorySectorHistory());
        var context = new MarketContextRebuilder(
            new PostgresKlineStore(db, versions, new AdjFactorPointCache()), market, heat);
        var refresher = new CloudDerivedDataRefresher(db, versions, market, (f, t) -> 0, context);
        refresher.rebuild(date, date);

        assertEquals(1, db.db().query("SELECT COUNT(*) AS n FROM cloud_snapshot WHERE as_of = ?",
            date).one(com.jujin.freeway.db.Row.class).orElseThrow().asInt("n"));
    }

    @Test
    void rebuildDerivesMissingUniverseAndCarriesFlags() {
        LocalDate prev = LocalDate.of(2026, 12, 3);
        LocalDate d1 = LocalDate.of(2026, 12, 4);
        LocalDate d2 = LocalDate.of(2026, 12, 5);

        long bars = versions.begin(CloudDatasets.BARS, "test:derived", null);
        for (LocalDate d : new LocalDate[]{d1, d2}) {
            db.db().execute("INSERT INTO cloud_bars(code,market,period,is_index,d,o,h,l,c,v,amt,"
                    + "ingest_id) VALUES ('600519','CN','D',0,?,1489.88,1518.51,1472.8,1513,"
                    + "57515,865815.1399,?)", d, bars);
        }
        versions.loaded(bars, 2, d1.toString(), d2.toString());
        versions.promote(CloudDatasets.BARS, bars, "v1");

        long universe = versions.begin(CloudDatasets.DAILY_UNIVERSE, "test:derived", null);
        db.db().execute("INSERT INTO cloud_daily_universe(code,market,as_of,is_st,tradeable,"
                + "liquid,ingest_id) VALUES ('600519','CN',?,1,0,1,?)", prev, universe);
        versions.loaded(universe, 1, prev.toString(), prev.toString());
        versions.promote(CloudDatasets.DAILY_UNIVERSE, universe, "v1");

        refresher().rebuild(d1, d2);

        for (LocalDate d : new LocalDate[]{d1, d2}) {
            var row = db.db().query("SELECT is_st, tradeable, liquid FROM cloud_daily_universe "
                    + "WHERE code='600519' AND as_of=?",
                d).one(com.jujin.freeway.db.Row.class).orElseThrow();
            assertEquals(1, row.asInt("is_st"), "ST 标记应逐日继承 @" + d);
            assertEquals(0, row.asInt("tradeable"), "ST 不可交易 @" + d);
            assertEquals(1, row.asInt("liquid"), "liquid 应继承 @" + d);
            assertEquals(1, db.db().query("SELECT COUNT(*) AS n FROM cloud_snapshot WHERE as_of=?",
                d).one(com.jujin.freeway.db.Row.class).orElseThrow().asInt("n"));
        }
    }

    private CloudDerivedDataRefresher refresher() {
        var market = new PostgresMarketSnapshotStore(db);
        var catalog = new CloudStockCatalog(db, versions);
        var sectors = new PostgresSectorStore(db, versions);
        var heat = new SectorHeatService(sectors, new com.jujin.agent.quant.factor.InMemorySectorHistory());
        var context = new MarketContextRebuilder(
            new PostgresKlineStore(db, versions, new AdjFactorPointCache()), market, heat);
        return new CloudDerivedDataRefresher(db, versions, market, (f, t) -> 0, context);
    }
}
