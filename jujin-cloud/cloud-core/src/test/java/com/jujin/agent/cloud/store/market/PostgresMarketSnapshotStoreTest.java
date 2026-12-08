package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.storage.port.MarketContextRow;
import com.jujin.agent.storage.port.SnapshotRow;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PostgresMarketSnapshotStoreTest {

    private CloudDatabase db;
    private PostgresMarketSnapshotStore store;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        store = new PostgresMarketSnapshotStore(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void chunkAndMarketContextRoundTrip() {
        var date = LocalDate.of(2026, 11, 3);
        store.upsertDailyChunk(date, List.of(
            new SnapshotRow("600519", date, false, true, true,
                1500.0, 1490.0, 1510.0, 1480.0, 1000, 20000.0),
            new SnapshotRow("000001", date, false, true, true,
                12.0, 11.8, 12.2, 11.7, 2000, 5000.0)));
        store.upsertMarketContext(new MarketContextRow(date, 66.0, 3.5, 2, 0.8,
            Map.of("白酒", 1.2)));

        assertEquals(2, store.getDailyChunk(date).orElseThrow().size());
        assertEquals(2, store.getDailyChunkMatrix(date).orElseThrow().size());
        assertEquals(1.2, store.getMarketContext(date).orElseThrow().sectorHeat().get("白酒"));
        assertTrue(store.getAllChunkMatrices(date, date).containsKey(date));
        assertTrue(store.getAllMarketContexts(date, date).containsKey(date));
    }
}
