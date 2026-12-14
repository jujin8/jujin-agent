package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 并发首插同一 kind 的新 factor name：不能撞主键（审计 B2）。 */
class CloudFactorCatalogConcurrencyTest {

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
    void concurrentNewNamesAllGetUniqueIds() throws Exception {
        var catalog = new CloudFactorCatalog(db);
        String kind = "conc" + (System.nanoTime() % 1_000_000_000L);   // column varchar(16)
        int n = 20;
        var ids = new ArrayList<Integer>();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(n)) {
            var futures = new ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < n; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    return catalog.idOf(kind, "name-" + index);
                }));
            }
            start.countDown();
            for (var future : futures) ids.add(future.get(30, TimeUnit.SECONDS));
        }
        assertEquals(n, new HashSet<>(ids).size(), "并发分配的 id 必须唯一: " + ids);
        assertEquals(n, catalog.names(kind).size());
    }
}
