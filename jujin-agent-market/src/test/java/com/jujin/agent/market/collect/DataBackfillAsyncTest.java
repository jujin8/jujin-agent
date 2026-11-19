package com.jujin.agent.market.collect;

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
        while (System.currentTimeMillis() < deadline && !"completed".equals(svc.loadProgress().status)) {
            Thread.sleep(20);
        }
        assertEquals("completed", svc.loadProgress().status);
        assertEquals("done", svc.loadProgress().phases.get("periods").status);
        assertFalse(svc.isRunning());
    }
}
