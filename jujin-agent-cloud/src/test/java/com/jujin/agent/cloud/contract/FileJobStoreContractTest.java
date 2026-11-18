package com.jujin.agent.cloud.contract;

import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.storage.db.FileJobStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

/** local 文件实现跑完整 JobStore 契约。 */
class FileJobStoreContractTest extends JobStoreContractTest {

    @TempDir Path home;
    private JobStore store;

    @BeforeEach
    void setUp() {
        store = new FileJobStore(home);
    }

    @Override protected JobStore store() { return store; }
}
