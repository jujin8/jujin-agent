package com.jujin.agent.session;

import com.jujin.agent.runtime.event.EventProtocol;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SessionStoreTest {
    private static final String ACC = "local";

    private static final class Fixture {
        final String namespace = "test-" + UUID.randomUUID();
        SessionStore store() { return new SessionStore(new InMemorySessionRepository(namespace)); }
    }

    private static EventProtocol.Envelope env(long seq, String type, Map<String, Object> data) {
        return new EventProtocol.Envelope(EventProtocol.VERSION, seq, type, 1_700_000_000_000L + seq, data);
    }

    @Test
    void appendIsIdempotentAndEventsAfterSupportsResume() {
        var store = new Fixture().store();
        store.append(ACC, "s1", env(1, "turn_started", Map.of("turn", 1)));
        store.append(ACC, "s1", env(2, "tool_started", Map.of("tool", "x")));
        store.append(ACC, "s1", env(2, "tool_started", Map.of("tool", "y")));

        assertEquals(2, store.events(ACC, "s1").size());
        assertEquals(List.of(2L), store.eventsAfter(ACC, "s1", 1)
            .stream().map(EventProtocol.Envelope::seq).toList());
        assertEquals("x", store.events(ACC, "s1").get(1).data().get("tool"));
    }

    @Test
    void nextSeqContinuesFromExistingNamespace() {
        var f = new Fixture();
        f.store().append(ACC, "s1", env(5, "turn_started", Map.of()));

        assertEquals(6, new SessionStore(new InMemorySessionRepository(f.namespace)).nextSeq(ACC, "s1"));
    }

    @Test
    void runningWithoutHeartbeatIsDerivedInterrupted() {
        var store = new Fixture().store();
        store.setTurnState(ACC, "s1", SessionStore.TurnState.RUNNING, 1, 1_700_000_000_001L);

        assertEquals(SessionStore.TurnState.INTERRUPTED, store.turnState(ACC, "s1", 60_000));

        store.heartbeat(ACC, "s1");
        assertEquals(SessionStore.TurnState.RUNNING, store.turnState(ACC, "s1", 60_000));

        store.markDead(ACC, "s1");
        assertEquals(SessionStore.TurnState.INTERRUPTED, store.turnState(ACC, "s1", 60_000));
    }

    @Test
    void archiveKeepsEventsAndMessagesRemainReadable() {
        var store = new Fixture().store();
        store.appendMessage(ACC, "s1", "user", "你好", 1, 1_700_000_000_001L);
        store.appendMessage(ACC, "s1", "assistant", "回答", 2, 1_700_000_000_002L);
        assertEquals(2, store.messages(ACC, "s1").size());
        assertTrue(store.visible(ACC, "s1"));

        store.setVisible(ACC, "s1", false);

        assertFalse(store.visible(ACC, "s1"));
        assertTrue(store.exists(ACC, "s1"));
        assertEquals(2, store.events(ACC, "s1").size());
        assertEquals("回答", store.messages(ACC, "s1").get(1).text());
    }

    @Test
    void queueRoundTripAndPendingScan() {
        var store = new Fixture().store();
        var queue = new SessionStore.SavedQueue(List.of(
            new SessionStore.QueuedItem("第一条", false, 1),
            new SessionStore.QueuedItem("第二条", true, 2)), true);

        store.saveQueue(ACC, "s1", queue);

        assertEquals(queue, store.loadQueue(ACC, "s1"));
        assertEquals(List.of(new SessionStore.PendingQueue(ACC, "s1", queue)), store.pendingQueues());
    }

    @Test
    void purgeRemovesEventsMetaAndQueue() {
        var store = new Fixture().store();
        store.append(ACC, "s1", env(1, "turn_started", Map.of()));
        store.saveQueue(ACC, "s1", new SessionStore.SavedQueue(
            List.of(new SessionStore.QueuedItem("排队", false, 1)), false));

        assertTrue(store.purge(ACC, "s1"));
        assertFalse(store.exists(ACC, "s1"));
        assertTrue(store.events(ACC, "s1").isEmpty());
        assertTrue(store.pendingQueues().isEmpty());
        assertFalse(store.purge(null, "s1"));
    }
}
