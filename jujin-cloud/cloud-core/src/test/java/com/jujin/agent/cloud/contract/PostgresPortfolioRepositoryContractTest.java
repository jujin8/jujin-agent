package com.jujin.agent.cloud.contract;

import com.jujin.agent.quant.portfolio.PortfolioRepository;
import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.engine.testkit.contract.PortfolioRepositoryContract;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.account.PostgresPortfolioRepository;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

/** Postgres 实现跑同一份组合仓储契约。 */
class PostgresPortfolioRepositoryContractTest extends PortfolioRepositoryContract {

    private CloudDatabase db;
    private PortfolioRepository repository;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        repository = new PostgresPortfolioRepository(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Override protected PortfolioRepository repository() { return repository; }
}
