package com.jujin.agent.local.adapters.session;

import com.jujin.agent.session.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 永久删除的存储契约：会话目录、事件、队列、缓存一起清掉。 */
class SessionPurgeTest {

    private static final String ACC = "local";

    @Test
    void purgeRemovesEverythingAndIsReported(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        new SessionRecorder(store, ACC, "gone", null).message("user", "删掉我");
        store.setVisible(ACC, "gone", false);
        store.saveQueue(ACC, "gone", new SessionStore.SavedQueue(List.of(
            new SessionStore.QueuedItem("排队", false, 1)), false));
        Path sessionDir = dir.resolve(com.jujin.agent.config.StoragePaths.accountPath(ACC, "sessions"))
            .resolve("gone");
        assertTrue(Files.isDirectory(sessionDir));

        assertTrue(store.purge(ACC, "gone"));

        assertFalse(store.exists(ACC, "gone"), "事件文件应删除");
        assertFalse(Files.exists(sessionDir), "整个会话目录应删除");
        assertTrue(store.sessions(ACC).stream().noneMatch(m -> "gone".equals(m.sessionId())));
        assertFalse(store.purge(ACC, "gone"), "重复删除应返回 false");
    }

    @Test
    void purgeUnknownSessionReturnsFalse(@TempDir Path dir) {
        assertFalse(new SessionStore(new FileSessionRepository(dir)).purge(ACC, "missing"));
    }
}
