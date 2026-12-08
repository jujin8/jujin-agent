package com.jujin.agent.local.adapters.session;

import com.jujin.agent.session.*;

import com.jujin.agent.runtime.event.EventProtocol;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** rewind 只追加标记；投影按 cutSeq 隐藏区间，且不能把旧标记隐藏的事件捞回来。 */
class SessionRewindTest {

    private static EventProtocol.Envelope e(long seq, String type, Map<String, Object> data) {
        return new EventProtocol.Envelope(EventProtocol.VERSION, seq, type, 1_700_000_000_000L + seq, data);
    }

    private static EventProtocol.Envelope turn(long seq, String turnId, String role, String text) {
        return e(seq, "message", Map.of("role", role, "text", text, "turnId", turnId));
    }

    private static EventProtocol.Envelope state(long seq, String turnId, String state) {
        return e(seq, "turn_state", Map.of("state", state, "turnId", turnId));
    }

    private static EventProtocol.Envelope rewind(long seq, long cut, String turnId, int hidden) {
        return e(seq, SessionRewind.EVENT_TYPE, Map.of(
            "cutSeq", cut, "throughTurnId", turnId, "hiddenTurns", hidden));
    }

    @Test
    void visibleHidesOnlyTheCutIntervalAndKeepsNewEvents() {
        var all = new ArrayList<EventProtocol.Envelope>();
        all.add(turn(1, "t1", "user", "第一问"));
        all.add(turn(2, "t1", "assistant", "第一答"));
        all.add(state(3, "t1", "IDLE"));
        all.add(turn(4, "t2", "user", "第二问"));
        all.add(turn(5, "t2", "assistant", "第二答"));
        all.add(state(6, "t2", "IDLE"));
        all.add(rewind(7, 3, "t1", 1));
        all.add(turn(8, "t3", "user", "重问"));
        all.add(turn(9, "t3", "assistant", "重答"));
        all.add(state(10, "t3", "IDLE"));

        var visible = SessionRewind.visible(all);
        assertEquals(List.of(1L, 2L, 3L, 7L, 8L, 9L, 10L),
            visible.stream().map(EventProtocol.Envelope::seq).toList());
    }

    @Test
    void secondRewindCannotResurrectPreviouslyHiddenEvents() {
        var all = new ArrayList<EventProtocol.Envelope>();
        all.add(turn(1, "t1", "user", "第一问"));
        all.add(turn(2, "t1", "assistant", "第一答"));
        all.add(state(3, "t1", "IDLE"));
        all.add(turn(4, "t2", "user", "第二问"));
        all.add(turn(5, "t2", "assistant", "第二答"));
        all.add(state(6, "t2", "IDLE"));
        all.add(rewind(7, 3, "t1", 1));
        all.add(turn(8, "t3", "user", "重问"));
        all.add(turn(9, "t3", "assistant", "重答"));
        all.add(state(10, "t3", "IDLE"));
        all.add(rewind(11, 10, "t3", 0));

        var visible = SessionRewind.visible(all);
        assertFalse(visible.stream().anyMatch(x -> x.seq() >= 4 && x.seq() <= 6),
            "第一次隐藏的区间不能被第二次捞回来：" + visible);
        assertTrue(visible.stream().anyMatch(x -> x.seq() == 1));
        assertTrue(visible.stream().anyMatch(x -> x.seq() == 9));
    }

    @Test
    void targetNeedsUsableAssistantAndCountsHiddenTurns() {
        var all = new ArrayList<EventProtocol.Envelope>();
        all.add(turn(1, "t1", "user", "第一问"));
        all.add(turn(2, "t1", "assistant", "第一答"));
        all.add(state(3, "t1", "IDLE"));
        all.add(turn(4, "t2", "user", "第二问"));
        all.add(turn(5, "t2", "assistant", "第二答"));
        all.add(state(6, "t2", "IDLE"));

        var target = SessionRewind.findTarget(all, "t1").orElseThrow();
        assertEquals(3, target.cutSeq(), "cut 必须包含目标轮的收尾状态");
        assertEquals(1, target.hiddenTurns());

        var failed = new ArrayList<>(all);
        failed.add(e(7, "message", Map.of("role", "assistant", "text", "失败",
            "turnId", "t3", "usable", false)));
        assertTrue(SessionRewind.findTarget(failed, "t3").isEmpty());
        assertTrue(SessionRewind.findTarget(all, "missing").isEmpty());
    }
}
