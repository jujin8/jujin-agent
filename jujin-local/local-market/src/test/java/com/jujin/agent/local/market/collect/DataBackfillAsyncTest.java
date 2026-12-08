package com.jujin.agent.local.market.collect;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DataBackfillAsyncTest {

    @TempDir
    Path home;

    private static DataBackfillService service(Path home) {
        return new DataBackfillService(home, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null);
    }

    @Test
    void startReturnsImmediatelyAndRunsInBackground() throws Exception {
        var svc = service(home);
        var started = svc.start(Set.of("periods"), List.of("600519"), null, false);

        assertNotNull(started);
        assertNotEquals("idle", started.status, "启动后立即有 running 进度");
        long deadline = System.currentTimeMillis() + 3_000;
        // runBackfill 先写 completed 进度，异步线程 finally 才清 running。
        // 两者之间有极短窗口；测试必须等到公开的 isRunning 也归零，而不是抢跑断言。
        while (System.currentTimeMillis() < deadline
                && !("completed".equals(svc.loadProgress().status) && !svc.isRunning())) {
            Thread.sleep(20);
        }
        assertEquals("completed", svc.loadProgress().status);
        assertEquals("done", svc.loadProgress().phases.get("periods").status);
        assertFalse(svc.isRunning());
    }
}
