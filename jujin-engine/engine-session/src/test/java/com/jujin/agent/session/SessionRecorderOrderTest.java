package com.jujin.agent.session;

import com.jujin.agent.runtime.event.EventProtocol;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 并发 recorder 的 seq/广播顺序必须一致，否则 SSE 断线续传会漏事件。 */
class SessionRecorderOrderTest {

    private static final String ACC = "local";
    private static final String SID = "s-order";

    @Test
    void concurrentRecordersWriteAndBroadcastInSeqOrder() throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var broadcast = java.util.Collections.synchronizedList(new ArrayList<Long>());
        var a = new SessionRecorder(store, ACC, SID, e -> broadcast.add(e.seq()));
        var b = new SessionRecorder(store, ACC, SID, e -> broadcast.add(e.seq()));

        var start = new CountDownLatch(1);
        Runnable writeA = () -> write(a, start);
        Runnable writeB = () -> write(b, start);
        var ta = Thread.ofVirtual().start(writeA);
        var tb = Thread.ofVirtual().start(writeB);
        start.countDown();
        ta.join();
        tb.join();

        var stored = store.events(ACC, SID).stream().map(EventProtocol.Envelope::seq).toList();
        assertEquals(200, stored.size());
        for (int i = 1; i < stored.size(); i++) {
            assertTrue(stored.get(i) > stored.get(i - 1),
                "落盘顺序必须严格递增: " + stored.get(i - 1) + " -> " + stored.get(i));
        }
        for (int i = 1; i < broadcast.size(); i++) {
            assertTrue(broadcast.get(i) > broadcast.get(i - 1),
                "广播顺序必须严格递增: " + broadcast.get(i - 1) + " -> " + broadcast.get(i));
        }
        assertEquals(stored, new ArrayList<>(broadcast), "广播序列与落盘序列一致");
    }

    private static void write(SessionRecorder recorder, CountDownLatch start) {
        try {
            assertTrue(start.await(2, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        for (int i = 0; i < 100; i++) recorder.message("user", "m" + i);
    }
}
