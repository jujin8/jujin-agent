package com.jujin.agent.cloud.store.diagnosis;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/** 反思副表按 key 原子更新，多副本并发写不同标的不会互相覆盖。 */
class PostgresDiagnosisMemoryStoreTest {

    private CloudDatabase db;
    private String account;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        account = "diag-refl-" + System.nanoTime();
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DELETE FROM cloud_diagnosis_reflection WHERE account_id = ?", account);
            db.db().execute("DELETE FROM cloud_diagnosis_memory WHERE account_id = ?", account);
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void concurrentPerKeySavesDoNotOverwriteEachOther() throws Exception {
        var io = new PostgresDiagnosisMemoryStore(db).forAccount(account);
        int keys = 16;
        var ready = new CountDownLatch(keys);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(keys)) {
            for (int i = 0; i < keys; i++) {
                final String key = "6005" + String.format("%02d", i) + "_value";
                final String value = "reflection-" + i;
                pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    io.saveLastReflection(key, value);
                    return null;
                });
            }
            ready.await();
            start.countDown();
        }
        var loaded = io.loadLastReflections();
        assertEquals(keys, loaded.size(), "并发保存不同 key 必须全部保留: " + loaded.keySet());
        for (int i = 0; i < keys; i++) {
            String key = "6005" + String.format("%02d", i) + "_value";
            assertEquals("reflection-" + i, loaded.get(key));
        }

        io.deleteLastReflection("600500_value");
        loaded = io.loadLastReflections();
        assertFalse(loaded.containsKey("600500_value"), "删除只应删目标 key");
        assertEquals(keys - 1, loaded.size());
        assertEquals("reflection-1", loaded.get("600501_value"));
    }
}
