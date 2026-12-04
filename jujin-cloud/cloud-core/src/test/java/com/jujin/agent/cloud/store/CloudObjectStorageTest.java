package com.jujin.agent.cloud.store;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class CloudObjectStorageTest {

    @TempDir
    Path root;

    private CloudDatabase db;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
    }

    @AfterEach
    void tearDown() {
        for (String key : new String[]{"agent.object.root",
            "agent.object.max-bucket-bytes.accounts",
            "agent.object.capacity.warn-percent",
            "agent.object.capacity.critical-percent"}) {
            System.clearProperty(key);
        }
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void reportsCriticalBucketCapacityFromScheduledCheck() throws Exception {
        System.setProperty("agent.object.root", root.toString());
        System.setProperty("agent.object.max-bucket-bytes.accounts", "5");
        System.setProperty("agent.object.capacity.warn-percent", "80");
        System.setProperty("agent.object.capacity.critical-percent", "95");
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        var storage = new CloudObjectStorage(db, symbols, root.resolve("data"));
        storage.put("accounts", "full.json", new byte[5], "application/json");
        var report = new CloudObjectStorageCapacity(storage, symbols).check();
        assertEquals(1, report.buckets().size());
        assertEquals("CRITICAL", report.buckets().get(0).level());
        assertTrue(report.critical());
    }

    @Test
    void usesConfiguredSharedFilesystemRoot() throws Exception {
        System.setProperty("agent.object.root", root.toString());
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        var storage = new CloudObjectStorage(db, symbols, root.resolve("data"));
        assertTrue(storage.usingFilesystem());
        storage.put("reports", "x.json", "ok".getBytes(), "application/json");
        assertEquals("ok", new String(storage.get("reports", "x.json").orElseThrow()));
    }
}
