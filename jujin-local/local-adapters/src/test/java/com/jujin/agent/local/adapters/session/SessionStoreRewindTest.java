package com.jujin.agent.local.adapters.session;

import com.jujin.agent.session.*;

import com.jujin.agent.runtime.event.EventProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 历史 API 的 messages 与 turn 状态必须按 rewind 投影；原始 events 仍保留。 */
class SessionStoreRewindTest {

    private static final String ACC = "local";
    private static final String SID = "s-rewind";

    private static void message(SessionStore store, long seq, String role, String text, String turnId) {
        store.append(ACC, SID, new EventProtocol.Envelope(EventProtocol.VERSION, seq, "message",
            1_700_000_000_000L + seq, Map.of("role", role, "text", text, "turnId", turnId)));
    }

    private static void state(SessionStore store, long seq, String state, String turnId) {
        store.append(ACC, SID, new EventProtocol.Envelope(EventProtocol.VERSION, seq, "turn_state",
            1_700_000_000_000L + seq, Map.of("state", state, "turnId", turnId)));
    }

    @Test
    void messagesAndTurnStateUseVisibleProjection(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        message(store, 1, "user", "第一问", "t1");
        message(store, 2, "assistant", "第一答", "t1");
        state(store, 3, "IDLE", "t1");
        message(store, 4, "user", "第二问", "t2");
        message(store, 5, "assistant", "第二答", "t2");
        state(store, 6, "IDLE", "t2");

        new SessionRecorder(store, ACC, SID, null).progress(SessionRewind.EVENT_TYPE,
            Map.of("cutSeq", 3, "throughTurnId", "t1", "hiddenTurns", 1));

        assertEquals(2, store.messages(ACC, SID).size(), "第二问/第二答应被隐藏");
        assertEquals("第一问", store.messages(ACC, SID).get(0).text());
        assertEquals(SessionStore.TurnState.IDLE, store.turnState(ACC, SID));
        assertEquals(7, store.events(ACC, SID).size(), "原始事件必须保留（含 rewind 标记）");
    }

    @Test
    void eventsAfterUsesVisibleProjection(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        message(store, 1, "user", "第一问", "t1");
        message(store, 2, "assistant", "第一答", "t1");
        state(store, 3, "IDLE", "t1");
        message(store, 4, "user", "第二问", "t2");
        message(store, 5, "assistant", "第二答", "t2");
        state(store, 6, "IDLE", "t2");
        new SessionRecorder(store, ACC, SID, null).progress(SessionRewind.EVENT_TYPE,
            Map.of("cutSeq", 3, "throughTurnId", "t1", "hiddenTurns", 1));

        var replay = store.eventsAfter(ACC, SID, 0);
        var texts = replay.stream()
            .filter(e -> "message".equals(e.type()))
            .map(e -> String.valueOf(e.data().get("text")))
            .toList();
        assertEquals(java.util.List.of("第一问", "第一答"), texts,
            "SSE 回放不能把 rewind 隐藏的第二问/第二答重新推出去: " + texts);
        assertTrue(replay.stream().anyMatch(e -> SessionRewind.EVENT_TYPE.equals(e.type())),
            "rewind 标记本身仍要保留，客户端才能解释截断");
    }
}
