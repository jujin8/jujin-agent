package com.jujin.agent.local.adapters.quant;

import com.jujin.agent.engine.testkit.contract.PortfolioRepositoryContract;
import com.jujin.agent.local.adapters.quant.FilePortfolioRepository;
import com.jujin.agent.quant.portfolio.PortfolioRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

/** local 文件实现跑完整组合仓储契约。 */
class FilePortfolioRepositoryContractTest extends PortfolioRepositoryContract {

    @TempDir Path home;
    private PortfolioRepository repository;

    @BeforeEach
    void setUp() {
        repository = new FilePortfolioRepository(home);
    }

    @Override protected PortfolioRepository repository() { return repository; }
}
