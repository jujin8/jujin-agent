package com.jujin.agent.local.adapters.memory;

import com.jujin.agent.storage.memory.AgentMemoryRepository;
import com.jujin.agent.engine.testkit.contract.MemoryRepositoryContract;
import com.jujin.agent.local.adapters.memory.FileAgentMemoryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

/** local 文件实现跑完整记忆仓储契约。 */
class FileMemoryRepositoryContractTest extends MemoryRepositoryContract {

    @TempDir Path home;
    private AgentMemoryRepository repository;

    @BeforeEach
    void setUp() {
        repository = new FileAgentMemoryRepository(home);
    }

    @Override protected AgentMemoryRepository repository() { return repository; }
}
