package com.jujin.agent.cloud.store.object;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;


import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

class CloudObjectStorageTest {

    private CloudDatabase db;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
    }

    @AfterEach
    void tearDown() {
        System.clearProperty("agent.object.max-bytes");
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void listSupportsLimitAndOffset() throws Exception {
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        var storage = new CloudObjectStorage(db, symbols);
        String bucket = "paged-" + java.util.UUID.randomUUID();
        for (int i = 1; i <= 5; i++) {
            storage.put(bucket, "k" + i, new byte[]{1}, "application/octet-stream");
        }
        var page = storage.list(bucket, "", 2, 1);
        assertEquals(2, page.size());
        assertEquals("k2", page.get(0).key());
        assertEquals("k3", page.get(1).key());
        assertEquals(5, storage.list(bucket, "", 0, 0).size(), "limit<=0 使用默认上限");
    }

    @Test
    void usesPostgresByDefaultAndRoundTrips() throws Exception {
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        var storage = new CloudObjectStorage(db, symbols);
        assertEquals("postgres", storage.backend());
        storage.put("reports", "x.json", "ok".getBytes(), "application/json");
        assertEquals("ok", new String(storage.get("reports", "x.json").orElseThrow()));
    }

    @Test
    void rejectsObjectsAboveConfiguredLimit() throws Exception {
        System.setProperty("agent.object.max-bytes", "4");
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        var storage = new CloudObjectStorage(db, symbols);
        assertEquals(4, storage.maxObjectBytes());
        assertThrows(IOException.class,
            () -> storage.put("reports", "too-big.json", new byte[5], "application/json"));
        storage.put("reports", "ok.json", new byte[4], "application/json");
    }
}
