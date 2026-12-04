package com.jujin.agent.cloud.contract;

import com.jujin.agent.abilities.portfolio.FilePortfolioRepository;
import com.jujin.agent.abilities.portfolio.PortfolioRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

/** local 文件实现跑完整组合仓储契约。 */
class FilePortfolioRepositoryContractTest extends PortfolioRepositoryContractTest {

    @TempDir Path home;
    private PortfolioRepository repository;

    @BeforeEach
    void setUp() {
        repository = new FilePortfolioRepository(home);
    }

    @Override protected PortfolioRepository repository() { return repository; }
}
