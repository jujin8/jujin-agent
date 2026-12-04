package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 命令补全只补缓存词，Tab 不能触发网络请求。 */
class TuiCompleterTest {

    @Test
    void completesCommandsAtLineStart() {
        assertTrue(TuiCompleter.suggestions("/he").contains("/help"));
        assertTrue(TuiCompleter.suggestions("/").contains("/status"));
        assertTrue(TuiCompleter.suggestions("hello").isEmpty());
    }

    @Test
    void completesKnownSubcommands() {
        assertTrue(TuiCompleter.suggestions("/diag ").contains("full"));
        assertTrue(TuiCompleter.suggestions("/diag f").contains("full"));
        assertTrue(TuiCompleter.suggestions("/sched ").contains("pause"));
        assertTrue(TuiCompleter.suggestions("/approvals ").contains("approve-all"));
        assertTrue(TuiCompleter.suggestions("/diag full").isEmpty(),
            "已有完整参数时不再猜下一个参数");
    }

    @Test
    void completesCachedSessionIds() {
        var completer = new TuiCompleter();
        completer.updateSessions(List.of("main", "tui-20261118-abcd"));

        assertTrue(completer.completions("/use ").contains("tui-20261118-abcd"));
        assertTrue(completer.completions("/use tui").contains("tui-20261118-abcd"));
        assertTrue(completer.completions("/status ").contains("main"));
        assertTrue(completer.completions("/history ma").contains("main"));
        assertTrue(completer.completions("/continue ").contains("main"));
        assertFalse(completer.completions("/use main").contains("main"),
            "已经输完整就不再补同一个 id");
    }

    @Test
    void completesCachedScheduleIdsAfterSubcommand() {
        var completer = new TuiCompleter();
        completer.updateSchedules(List.of("sch-1", "sch-2"));

        assertTrue(completer.completions("/sched pause ").contains("sch-1"));
        assertTrue(completer.completions("/sched resume sch-").contains("sch-2"));
        assertTrue(completer.completions("/sched runs ").contains("sch-1"));
        assertTrue(completer.completions("/sched run sch-1").isEmpty(),
            "已经输完整 id 后不再猜");
    }

    @Test
    void parsesIdsAndKeepsNullOnBadPayload() {
        assertEquals(List.of("main", "chat-1"), TuiCompleter.sessionIds(
            "{\"sessions\":[{\"id\":\"main\"},{\"id\":\"chat-1\"}]}"));
        assertEquals(List.of("sch-1"), TuiCompleter.scheduleIds(
            "{\"schedules\":[{\"id\":\"sch-1\"}]}"));
        assertNull(TuiCompleter.sessionIds(null));
        assertNull(TuiCompleter.sessionIds("not-json"));
        assertTrue(TuiCompleter.sessionIds("{\"sessions\":[]}").isEmpty());
    }
}
