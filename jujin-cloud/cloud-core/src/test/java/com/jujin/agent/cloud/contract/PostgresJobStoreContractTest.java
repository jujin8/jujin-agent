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

    @Override protected JobStore store() { return store; }
}
