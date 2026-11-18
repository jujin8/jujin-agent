package com.jujin.agent.cloud.contract;

import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.storage.db.FileRunStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

/** local 文件实现跑完整 RunStore 契约。 */
class FileRunStoreContractTest extends RunStoreContractTest {

    @TempDir Path home;
    private RunStore store;

    @BeforeEach
    void setUp() {
        store = new FileRunStore(home);
    }

    @Override protected RunStore store() { return store; }
}
