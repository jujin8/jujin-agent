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

class MarketCapServiceTest {

    @Test
    void readsTotalMcapAndFallsBackToLatestDate(@TempDir Path dir) {
        var dbs = new PublicDatabases(symbols(), dir);
        dbs.bootstrapAll();
        var store = new PayloadStore(dbs);
        LocalDate d = LocalDate.of(2026, 11, 24);
        store.upsert("valuation", "600519", d,
            "{\"date\":\"2026-11-24\",\"peTtm\":20.0,\"totalMcap\":1000000}");
        store.upsert("valuation", "000001", d,
            "{\"date\":\"2026-11-24\",\"peTtm\":5.0,\"totalMcap\":500000}");

        var service = new MarketCapService(store);
        var caps = service.marketCaps(d.plusDays(1)).orElseThrow();

        assertEquals(d, caps.date(), "请求日无数据时回退到最近一份");
        assertEquals(2, caps.byCode().size());
        assertEquals(1000000.0, caps.byCode().get("600519"), 1e-9);
        assertEquals(500000.0, caps.byCode().get("000001"), 1e-9);
    }

    @Test
    void missingTableReturnsEmpty(@TempDir Path dir) {
        var dbs = new PublicDatabases(symbols(), dir);
        dbs.bootstrapAll();
        var service = new MarketCapService(new PayloadStore(dbs));
        assertTrue(service.marketCaps(LocalDate.of(2026, 11, 24)).isEmpty());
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
