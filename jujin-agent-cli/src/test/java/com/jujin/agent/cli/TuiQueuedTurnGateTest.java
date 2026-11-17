package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 排队等待不能把上一轮的终态或旧历史当成本轮开始。 */
class TuiQueuedTurnGateTest {

    private static final long QUEUED_AT = 1_700_000_000_000L;

    @Test
    void ignoresPreviousTurnUntilOwnUserMessageArrives() {
        var gate = new TuiMain.QueuedTurnGate("再查一下", QUEUED_AT);

        assertFalse(gate.accept(frame("turn_state", QUEUED_AT + 10, Map.of("state", "IDLE"))));
        assertFalse(gate.accept(frame("finished", QUEUED_AT + 20, Map.of())));
        assertFalse(gate.accept(message("assistant", "再查一下", QUEUED_AT + 30)));
        assertFalse(gate.active());

        assertTrue(gate.accept(message("user", "再查一下", QUEUED_AT + 100)));
        assertTrue(gate.active());
        assertTrue(gate.accept(frame("turn_state", QUEUED_AT + 200, Map.of("state", "IDLE"))));
    }

    @Test
    void canMarkAnAlreadySeenQueuedMessageActive() {
        var gate = new TuiMain.QueuedTurnGate("继续", QUEUED_AT);
        var own = message("user", "继续", QUEUED_AT + 100);
        assertTrue(gate.matches(own));
        assertFalse(gate.active());
        gate.markActive();
        assertTrue(gate.active());
        assertTrue(gate.accept(frame("finished", QUEUED_AT + 200, Map.of())));
    }

    @Test
    void ignoresUserMessageWithDifferentTextOrBeforeQueuedAt() {
        var gate = new TuiMain.QueuedTurnGate("继续", QUEUED_AT);

        assertFalse(gate.accept(message("user", "继续", QUEUED_AT - 5_000)));
        assertFalse(gate.accept(message("user", "别的", QUEUED_AT + 100)));
        assertFalse(gate.accept(message("assistant", "继续", QUEUED_AT + 100)));
        assertFalse(gate.active());
    }

    private static SessionEventClient.Frame frame(String type, long at, Map<String, Object> data) {
        return new SessionEventClient.Frame(1, at, type, at, data);
    }

    private static SessionEventClient.Frame message(String role, String text, long at) {
        return frame("message", at, Map.of("role", role, "text", text));
    }
}
