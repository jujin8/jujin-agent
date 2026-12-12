package com.jujin.agent.cloud.store.account;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PostgresWatchlistStoreTest {

    private CloudDatabase db;
    private PostgresWatchlistStore store;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        store = new PostgresWatchlistStore(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void corruptSnapshotIsNotSilentlyConvertedToEmptyAndOverwritten() {
        String original = "{not-json";
        db.db().execute("INSERT INTO cloud_watchlist(account_id, market, stocks, updated_at, version) "
                + "VALUES (?, ?, ?, ?, ?)",
            "corrupt-account", Market.CN.name(), original, System.currentTimeMillis(), 0);

        var loadFailure = assertThrows(IllegalStateException.class,
            () -> store.load("corrupt-account", Market.CN));
        assertTrue(loadFailure.getMessage().contains("数据损坏"));

        var updateFailure = assertThrows(IllegalStateException.class,
            () -> store.update("corrupt-account", Market.CN, stocks -> {
                stocks.add("600519");
                return stocks;
            }));
        assertTrue(updateFailure.getMessage().contains("数据损坏"));

        String persisted = db.db().query(
            "SELECT stocks FROM cloud_watchlist WHERE account_id = ? AND market = ?",
            "corrupt-account", Market.CN.name())
            .one(com.jujin.freeway.db.Row.class)
            .orElseThrow().asString("stocks");
        assertEquals(original, persisted, "读/改失败后必须保留原始损坏快照供恢复");
    }
}
