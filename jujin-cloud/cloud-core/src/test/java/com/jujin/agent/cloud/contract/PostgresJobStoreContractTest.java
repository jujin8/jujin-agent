package com.jujin.agent.cloud.contract;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.job.PostgresJobStore;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

/** Postgres 实现跑同一份 JobStore 契约。 */
class PostgresJobStoreContractTest extends JobStoreContractTest {

    private CloudDatabase db;
    private JobStore store;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        store = new PostgresJobStore(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @org.junit.jupiter.api.Test
    void concurrentSavesRetryCasInsteadOfSilentlyDroppingUpdates() throws Exception {
        store.save(new JobStore.Job("job-cas", "diagnosis", JobStore.RUNNING,
            0, "start", java.util.Map.of("writer", "initial"), System.currentTimeMillis(), 0));
        var secondStore = new PostgresJobStore(db);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            var start = new java.util.concurrent.CountDownLatch(1);
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 32; i++) {
                final int value = i;
                tasks.add(pool.submit(() -> {
                    start.await();
                    var target = (value & 1) == 0 ? store : secondStore;
                    target.save(new JobStore.Job("job-cas", "diagnosis", JobStore.RUNNING,
                        value, "update-" + value, java.util.Map.of("writer", String.valueOf(value)),
                        System.currentTimeMillis(), 0));
                    return null;
                }));
            }
            start.countDown();
            for (var task : tasks) task.get();
        } finally {
            pool.shutdownNow();
        }
        var saved = store.get("job-cas").orElseThrow();
        org.junit.jupiter.api.Assertions.assertEquals(33, saved.version(),
            "每次成功提交都必须推进版本；CAS 冲突不能静默丢弃调用方更新");
    }

    @org.junit.jupiter.api.Test
    void corruptJobPayloadIsNotSilentlyReturnedAsEmptyData() {
        long now = System.currentTimeMillis();
        store.save(new JobStore.Job("job-corrupt-payload", "diagnosis",
            JobStore.RUNNING, 20, "running", java.util.Map.of("cursor", "important"),
            now, 0));
        db.db().execute("UPDATE cloud_job SET data = ? WHERE job_id = ?",
            "{ definitely-not-json", "job-corrupt-payload");

        var error = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> store.get("job-corrupt-payload"));
        org.junit.jupiter.api.Assertions.assertTrue(error.getMessage().contains("拒绝"),
            error.getMessage());
    }

    @Override protected JobStore store() { return store; }
}
