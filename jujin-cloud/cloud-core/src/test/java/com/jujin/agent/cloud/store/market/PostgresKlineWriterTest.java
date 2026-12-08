package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PostgresKlineWriterTest {

    private CloudDatabase db;
    private PostgresKlineWriter writer;
    private PostgresKlineStore reader;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        var versions = new CloudDataVersionStore(db);
        writer = new PostgresKlineWriter(db, versions);
        reader = new PostgresKlineStore(db, versions, new AdjFactorPointCache());
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?",
                CloudDatasets.BARS);
            db.db().execute("DELETE FROM cloud_data_ingest WHERE source = 'live:kline'");
            db.db().execute("DELETE FROM cloud_bars");
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void liveWriterCreatesActiveIngestAndReaderSeesUpserts() {
        var d = LocalDate.parse("2026-11-03");
        var bar = com.jujin.agent.cloud.CloudTestBars.bar(d, new BigDecimal("10"), new BigDecimal("11"),
            new BigDecimal("9"), new BigDecimal("10.5"), 100, new BigDecimal("1000"));
        assertEquals(1, writer.upsert(List.of(bar), "600519", Market.CN, KlinePeriod.DAILY));
        assertEquals(10.5, reader.queryRaw("600519", Market.CN, KlinePeriod.DAILY, d, d)
            .getFirst().close().doubleValue());

        var updated = com.jujin.agent.cloud.CloudTestBars.bar(d, new BigDecimal("10"), new BigDecimal("11"),
            new BigDecimal("9"), new BigDecimal("10.8"), 200, new BigDecimal("2000"));
        assertEquals(1, writer.upsert(List.of(updated), "600519", Market.CN, KlinePeriod.DAILY));
        assertEquals(10.8, reader.queryRaw("600519", Market.CN, KlinePeriod.DAILY, d, d)
            .getFirst().close().doubleValue());
    }

    @Test
    void indexWritesUseSeparateNamespace() {
        var d = LocalDate.parse("2026-11-03");
        var bar = com.jujin.agent.cloud.CloudTestBars.bar(d, new BigDecimal("3000"), new BigDecimal("3010"),
            new BigDecimal("2990"), new BigDecimal("3000"), 10, new BigDecimal("100"));
        assertEquals(1, writer.upsertIndex(List.of(bar), "000001", Market.CN, KlinePeriod.DAILY));
        assertTrue(reader.query("000001", Market.CN, KlinePeriod.DAILY, d, d).isEmpty());
        assertEquals(1, reader.queryIndex("000001", Market.CN, KlinePeriod.DAILY, d, d).size());
    }
}
