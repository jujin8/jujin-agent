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
