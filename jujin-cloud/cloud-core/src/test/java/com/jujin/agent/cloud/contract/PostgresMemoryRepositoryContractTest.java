package com.jujin.agent.cloud.contract;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.engine.testkit.contract.MemoryRepositoryContract;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.account.PostgresMemoryRepository;
import com.jujin.agent.storage.memory.AgentMemoryRepository;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

/** Postgres 实现跑同一份记忆仓储契约。 */
class PostgresMemoryRepositoryContractTest extends MemoryRepositoryContract {

    private CloudDatabase db;
    private AgentMemoryRepository repository;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        repository = new PostgresMemoryRepository(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Override protected AgentMemoryRepository repository() { return repository; }
}
