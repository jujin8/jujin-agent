package com.jujin.agent.cloud;

import com.jujin.agent.cloud.adapter.market.CloudStockClassification;


import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.PostgresMarketSnapshotStore;
import com.jujin.agent.cloud.store.market.PostgresSectorStore;
import com.jujin.agent.storage.port.SnapshotRow;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CloudSectorDeriverTest {

    private static final LocalDate PREV = LocalDate.of(2026, 12, 3);
    private static final LocalDate DATE = LocalDate.of(2026, 12, 4);

    private CloudDatabase db;
    private PostgresSectorStore sectors;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        var versions = new CloudDataVersionStore(db);
        sectors = new PostgresSectorStore(db, versions);
        db.db().execute("INSERT INTO cloud_stock(code,name,market,exchange,board,area,industry,"
                + "concepts) VALUES ('600519','贵州茅台','CN','SSE','MAIN','贵州','白酒',"
                + "'[\"消费\"]')");
        db.db().execute("INSERT INTO cloud_stock(code,name,market,exchange,board,area,industry,"
                + "concepts) VALUES ('000858','五粮液','CN','SZSE','MAIN','四川','白酒',"
                + "'[\"消费\"]')");

        var snapshots = new PostgresMarketSnapshotStore(db);
        snapshots.upsertDailyChunk(PREV, List.of(
            row("600519", PREV, 10), row("000858", PREV, 20)));
        snapshots.upsertDailyChunk(DATE, List.of(
            row("600519", DATE, 12), row("000858", DATE, 20)));

        var deriver = new com.jujin.agent.market.derive.SectorDeriver(snapshots,
            new CloudStockClassification(db), sectors);
        assertEquals(2, deriver.derive(PREV, DATE),
            "白酒行业 + 消费概念，各 2 只成分股");
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void derivesIndustryAndConceptChangePercent() {
        var industries = sectors.query("derived", "industry", DATE, DATE).getFirst().sectors();
        var white = industries.stream().filter(s -> s.name().equals("白酒")).findFirst()
            .orElseThrow();
        assertEquals(10.0, white.changePct(), 1e-9);
        assertEquals(2, white.stockCount());
        assertEquals("贵州茅台", white.leader());

        var concepts = sectors.query("derived", "concept", DATE, DATE).getFirst().sectors();
        var consumer = concepts.stream().filter(s -> s.name().equals("消费")).findFirst()
            .orElseThrow();
        assertEquals(10.0, consumer.changePct(), 1e-9);
        assertEquals(2, consumer.stockCount());
    }

    private static SnapshotRow row(String code, LocalDate date, double close) {
        return new SnapshotRow(code, date, false, true, true,
            close, close, close, close, 100, 1000);
    }
}
