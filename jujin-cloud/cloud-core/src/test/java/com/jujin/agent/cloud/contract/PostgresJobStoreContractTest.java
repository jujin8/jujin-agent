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
