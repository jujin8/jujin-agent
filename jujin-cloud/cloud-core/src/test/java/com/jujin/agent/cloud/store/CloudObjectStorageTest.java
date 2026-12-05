package com.jujin.agent.cloud.store;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;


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
}
