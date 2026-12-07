package com.jujin.agent.cloud;

import com.jujin.agent.cloud.adapter.market.CloudStockCatalog;


import com.jujin.agent.cloud.store.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.QuoteSqliteImporter;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class CloudStockCatalogTest {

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
    void catalogsCodesFromActiveBars() {
        long ingest = versions.begin(QuoteSqliteImporter.BARS, "test:catalog", null);
        for (String code : new String[]{"600519", "000001"}) {
            db.db().execute("INSERT INTO cloud_bars(code,market,period,is_index,d,o,h,l,c,v,amt,"
                    + "ingest_id) VALUES (?,'CN','D',0,?,10,11,9,10,100,1000,?)",
                code, LocalDate.of(2026, 12, 4), ingest);
        }
        versions.loaded(ingest, 2, "2026-12-04", "2026-12-04");
        versions.promote(QuoteSqliteImporter.BARS, ingest, "v1");

        var catalog = new CloudStockCatalog(db, versions);
        assertEquals(2, catalog.size());
        assertNotNull(catalog.getIdentity("600519"));
        assertEquals(1, catalog.search("6005", 10).size());
        assertTrue(catalog.search("000001", 10).getFirst().name().equals("000001"));
    }
}
