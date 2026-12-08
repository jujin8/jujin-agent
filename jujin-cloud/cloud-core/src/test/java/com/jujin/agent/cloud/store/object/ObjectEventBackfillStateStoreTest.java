package com.jujin.agent.cloud.store.object;

import com.jujin.agent.engine.testkit.InMemoryObjectStorage;
import com.jujin.agent.market.port.EventBackfillPort;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class ObjectEventBackfillStateStoreTest {

    @Test
    void progressAndCursorSurviveStoreRecreation() {
        var objects = new InMemoryObjectStorage();
        var store = new ObjectEventBackfillStateStore(objects);
        var progress = new EventBackfillPort.Progress(false, "completed", 100, "完成",
            LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 8), 8, 8,
            "2026-12-08T10:00:00Z");
        store.save(progress);
        store.writeNewsCursor(17);

        var reopened = new ObjectEventBackfillStateStore(objects);
        var loaded = reopened.load();
        assertNotNull(loaded);
        assertEquals("completed", loaded.phase());
        assertEquals(100, loaded.percent());
        assertTrue(loaded.message().contains("上次进程已结束"));
        assertEquals(7, reopened.readNewsCursor(10));
    }
}
