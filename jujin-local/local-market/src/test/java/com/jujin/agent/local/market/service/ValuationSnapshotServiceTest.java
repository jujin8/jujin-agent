package com.jujin.agent.local.market.service;

import com.jujin.agent.local.storage.db.PayloadStore;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.freeway.ioc.symbol.SymbolSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class ValuationSnapshotServiceTest {

    @Test
    void readsPePbPsAndMcapForWholeMarket(@TempDir Path dir) {
        var dbs = new PublicDatabases(symbols(), dir);
        dbs.bootstrapAll();
        var store = new PayloadStore(dbs);
        LocalDate d = LocalDate.of(2026, 11, 24);
        store.upsert("valuation", "600519", d,
            "{\"date\":\"2026-11-24\",\"peTtm\":20.1,\"pbMrq\":7.8,"
                + "\"psTtm\":10.2,\"pcfOcfTtm\":25.0,\"totalMcap\":2500000000000}");
        store.upsert("valuation", "000858", d,
            "{\"date\":\"2026-11-24\",\"peTtm\":18.0,\"pbMrq\":5.0,"
                + "\"psTtm\":6.0,\"pcfOcfTtm\":15.0,\"totalMcap\":500000000000}");

        var service = new ValuationSnapshotService(store);
        var snap = service.valuation(d.plusDays(1)).orElseThrow();

        assertEquals(d, snap.date(), "请求日无数据时回退到最近一份");
        assertEquals(2, snap.byCode().size());
        assertEquals(20.1, snap.byCode().get("600519").peTtm().doubleValue(), 1e-9);
        assertEquals(7.8, snap.byCode().get("600519").pbMrq().doubleValue(), 1e-9);
        assertEquals(2.5e12, snap.byCode().get("600519").totalMcap().doubleValue(), 1e-9);
    }

    @Test
    void emptyTableReturnsEmpty(@TempDir Path dir) {
        var dbs = new PublicDatabases(symbols(), dir);
        dbs.bootstrapAll();
        var service = new ValuationSnapshotService(new PayloadStore(dbs));
        assertTrue(service.valuation(LocalDate.of(2026, 11, 24)).isEmpty());
    }

    private static SymbolSource symbols() {
        return new SymbolSource() {
            @Override public String resolve(String key) { return null; }
            @Override public String resolve(String key, String def) { return def; }
            @Override public <T> T resolve(SymbolSpec<T> spec) { return spec.defaultValue(); }
            @Override public String expand(String input) { return input; }
        };
    }
}
