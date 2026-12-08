package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class CloudDataVersionLiveTest {

    private static final String DATASET = "test.live.concurrent";
    private CloudDatabase db;
    private CloudDataVersionStore versions;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
        db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?", DATASET);
        db.db().execute("DELETE FROM cloud_data_ingest WHERE dataset = ?", DATASET);
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?", DATASET);
            db.db().execute("DELETE FROM cloud_data_ingest WHERE dataset = ?", DATASET);
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void concurrentFirstWritesShareOneLiveIngest() throws Exception {
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<Long> a = pool.submit(() -> {
                ready.countDown();
                start.await();
                return versions.ensureLiveIngest(DATASET, "test:a").ingestId();
            });
            Future<Long> b = pool.submit(() -> {
                ready.countDown();
                start.await();
                return versions.ensureLiveIngest(DATASET, "test:b").ingestId();
            });
            ready.await();
            start.countDown();
            assertEquals(a.get(), b.get());
        }
        assertEquals(1, db.db().query("SELECT COUNT(*) AS n FROM cloud_data_ingest WHERE dataset = ?",
                DATASET).one(Row.class).orElseThrow().asLong("n"));
        assertTrue(versions.active(DATASET).isPresent());
    }
}
