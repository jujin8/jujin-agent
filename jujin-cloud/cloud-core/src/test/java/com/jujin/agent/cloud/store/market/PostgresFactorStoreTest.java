package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.TechRow;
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

class PostgresFactorStoreTest {

    private CloudDatabase db;
    private PostgresFactorStore store;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        // 这是 legacy 表回退测试；先清掉其它测试可能留下的 active version，
        // 否则 reader 会正确优先读 active v2 而不是本测试写入的 legacy 行。
        db.db().execute("DELETE FROM cloud_data_version WHERE dataset LIKE 'factor.%'");
        db.db().execute("DELETE FROM cloud_factor");
        db.db().execute("DELETE FROM cloud_tech");
        db.db().execute("DELETE FROM cloud_factor_v2");
        db.db().execute("DELETE FROM cloud_tech_v2");
        store = new PostgresFactorStore(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void factorsTechAndAvailableDatesRoundTrip() {
        var date = LocalDate.of(2026, 11, 3);
        var before = store.dataVersion();
        store.upsertFactorsBatch(List.of(
            new FactorRow("600519", date, Map.of("VALUE", 88.5, "MOMENTUM", 70.0), 2),
            new FactorRow("000001", date, Map.of("VALUE", 60.0), 1)));
        assertNotEquals(before, store.dataVersion(), "写入 legacy 因子后逻辑版本必须变化");
        store.upsertTechBatch(List.of(
            new TechRow("600519", date, "{\"RSI\":66.2,\"MACD\":1.4}")));

        assertEquals(2, store.getAllFactorsForDate(date).size());
        assertEquals(88.5, store.getFactors("600519", date).get("VALUE"));
        assertEquals(66.2, store.getAllTechForDate(date).get("600519").get("RSI"));
        assertTrue(store.availableDates().contains(date));
        assertEquals(date, store.latestAvailableDate().orElseThrow());
        assertEquals(2, store.totalFactorCount());

        store.truncateTech();
        assertTrue(store.getAllTechForDate(date).isEmpty());
        assertEquals(2, store.getAllFactorsForDate(date).size());
        store.truncateAll();
        assertTrue(store.availableDates().isEmpty());
    }
}
