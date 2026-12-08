package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.FactorPoint;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PostgresAdjFactorWriterTest {

    private CloudDatabase db;
    private PostgresAdjFactorWriter writer;
    private PostgresAdjFactorStore reader;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        var versions = new CloudDataVersionStore(db);
        writer = new PostgresAdjFactorWriter(db, versions, new AdjFactorPointCache());
        reader = new PostgresAdjFactorStore(db, versions);
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?",
                CloudDatasets.ADJ_FACTOR);
            db.db().execute("DELETE FROM cloud_data_ingest WHERE source = 'live:adj-factor'");
            db.db().execute("DELETE FROM cloud_adj_factor");
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void saveIsFullReplaceAndReaderSeesActivePoints() {
        var d1 = LocalDate.parse("2026-10-01");
        var d2 = LocalDate.parse("2026-11-01");
        writer.save("600519", Market.CN, List.of(
            new FactorPoint(d1, 1.0), new FactorPoint(d2, 1.2)));
        assertEquals(2, reader.points("600519").size());
        assertTrue(reader.hasFactors("600519", Market.CN));

        writer.save("600519", Market.CN, List.of(new FactorPoint(d1, 1.5)));
        assertEquals(1, reader.points("600519").size());
        assertEquals(1.5, reader.points("600519").getFirst().factor());
    }
}
