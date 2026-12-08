package com.jujin.agent.cloud.store;

import com.jujin.agent.cloud.store.market.PostgresKlineWriter;

import com.jujin.agent.cloud.store.market.CloudDatasets;

import com.jujin.agent.cloud.store.market.CloudDataVersionStore;

import com.jujin.agent.cloud.store.job.PostgresRunJobQueue;

import com.jujin.agent.cloud.store.job.PostgresRunStore;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/** 模拟两个 Cloud Runner 实例同时进入关键管线。 */
class CloudPipelineConcurrencyTest {

    private static final String CODE = "IT-CONCURRENT";
    private CloudDatabase db;
    private CloudDataVersionStore versions;
    private final java.util.List<CloudDatabase> workers = new java.util.ArrayList<>();

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        versions = new CloudDataVersionStore(db);
        db.db().execute("DELETE FROM cloud_bars WHERE code = ?", CODE);
        db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?", CloudDatasets.BARS);
        db.db().execute("DELETE FROM cloud_data_ingest WHERE dataset = ?", CloudDatasets.BARS);
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DELETE FROM cloud_bars WHERE code = ?", CODE);
            db.db().execute("DELETE FROM cloud_data_version WHERE dataset = ?", CloudDatasets.BARS);
            db.db().execute("DELETE FROM cloud_data_ingest WHERE dataset = ?", CloudDatasets.BARS);
            db.close();
        }
        for (var worker : workers) worker.close();
        workers.clear();
        PostgresTestSupport.clear();
    }

    @Test
    void twoWorkersWritingKlineShareOneLiveIngest() throws Exception {
        var dbA = workerDb();
        var dbB = workerDb();
        var writerA = new PostgresKlineWriter(dbA, new CloudDataVersionStore(dbA));
        var writerB = new PostgresKlineWriter(dbB, new CloudDataVersionStore(dbB));
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                ready.countDown(); start.await();
                return writerA.upsert(bars("2024-01-02", "2024-01-03"), CODE, Market.CN,
                    KlinePeriod.DAILY);
            });
            var b = pool.submit(() -> {
                ready.countDown(); start.await();
                return writerB.upsert(bars("2024-01-04", "2024-01-05"), CODE, Market.CN,
                    KlinePeriod.DAILY);
            });
            ready.await(); start.countDown();
            assertTrue(a.get() >= 0);
            assertTrue(b.get() >= 0);
        }
        assertEquals(4, countBars());
        assertEquals(1, countIngests());
        assertTrue(versions.active(CloudDatasets.BARS).isPresent());
    }

    @Test
    void twoWorkersCannotClaimSameDurableJob() throws Exception {
        var runs = new PostgresRunStore(db);
        var queue = new PostgresRunJobQueue(db);
        String kind = "test.concurrent." + System.nanoTime();
        var run = runs.create(kind, "queue-concurrent-" + System.nanoTime(), "concurrent");
        assertTrue(queue.enqueue(new RunJobDispatch.Job(run.id(), kind,
            "acct", Map.of("code", CODE))));
        var queueA = new PostgresRunJobQueue(workerDb());
        var queueB = new PostgresRunJobQueue(workerDb());
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                ready.countDown(); start.await();
                return queueA.claim("worker-a", kind, Duration.ofSeconds(30)).isPresent();
            });
            var b = pool.submit(() -> {
                ready.countDown(); start.await();
                return queueB.claim("worker-b", kind, Duration.ofSeconds(30)).isPresent();
            });
            ready.await(); start.countDown();
            assertEquals(1, (a.get() ? 1 : 0) + (b.get() ? 1 : 0));
        }
    }

    private CloudDatabase workerDb() {
        var worker = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        workers.add(worker);
        return worker;
    }

    private int countBars() {
        return Math.toIntExact(db.db().query(
            "SELECT COUNT(*) AS n FROM cloud_bars WHERE code = ?", CODE)
            .one(Row.class).map(r -> r.asLong("n")).orElse(0L));
    }

    private int countIngests() {
        return Math.toIntExact(db.db().query(
            "SELECT COUNT(*) AS n FROM cloud_data_ingest WHERE dataset = ?",
            CloudDatasets.BARS).one(Row.class).map(r -> r.asLong("n")).orElse(0L));
    }

    private static List<KLineBar> bars(String... dates) {
        return java.util.Arrays.stream(dates).map(d -> (KLineBar) new KLineBar() {
            @Override public LocalDate date() { return LocalDate.parse(d); }
            @Override public BigDecimal open() { return BigDecimal.TEN; }
            @Override public BigDecimal high() { return BigDecimal.valueOf(11); }
            @Override public BigDecimal low() { return BigDecimal.valueOf(9); }
            @Override public BigDecimal close() { return BigDecimal.valueOf(10); }
            @Override public long volume() { return 100; }
        }).toList();
    }
}
