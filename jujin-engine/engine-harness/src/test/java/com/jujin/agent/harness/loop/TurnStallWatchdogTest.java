package com.jujin.agent.harness.loop;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.harness.session.SessionHub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 零事件看门狗：**还活着但没进展**时要主动说一句。
 *
 * <p>客户端只能看见事件流，而"没有事件"在流里就是沉默 —— 沉默没法显示成"可能卡住了"，
 * 用户看到的是永远转圈。所以必须有人主动推一条。
 */
class TurnStallWatchdogTest {

    private static final String ACC = AccountContext.LOCAL_ID;
    private static final String SID = "s1";

    private static TurnRunner runner(SessionStore store, long stallMs) {
        return new TurnRunner(store, new SessionHub(store), true, 48_000, null, 0, stallMs,
            new InMemoryTurnLeaseStore());
    }

    /** 手工造一个"实质进展"事件；seq 要避开 recorder 自己分配的号，否则会被当重复丢弃。 */
    private static void progress(SessionStore store, long seq) {
        store.append(ACC, SID, new com.jujin.agent.runtime.event.EventProtocol.Envelope(
            com.jujin.agent.runtime.event.EventProtocol.VERSION, seq, "tool_started", seq,
            Map.of("tool", "get_quote")));
    }

    /** 久无实质事件 → 推一条 turn_stalled（含"可以怎么办"）。 */
    @Test
    void emitsOnceWhenStalled(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = runner(store, 30);           // 30ms 没进展就算卡住
        store.heartbeat(ACC, SID);
        progress(store, 1);
        Thread.sleep(60);

        var recorder = new SessionRecorder(store, ACC, SID, e -> { });
        turns.watchStall(recorder, ACC, SID);

        var stalled = store.events(ACC, SID).stream()
            .filter(e -> "turn_stalled".equals(e.type())).toList();
        assertEquals(1, stalled.size(), "应推一条卡住提示");
        assertTrue(stalled.get(0).data().get("hint") != null, "要告诉用户能怎么办");
        assertTrue(((Number) stalled.get(0).data().get("idleSeconds")).longValue() >= 0);
    }

    /** 同一段卡住只推一次：每 15 秒刷一条比不提示更烦。 */
    @Test
    void doesNotSpamWithinTheSameStall(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = runner(store, 30);
        store.heartbeat(ACC, SID);
        progress(store, 1);
        Thread.sleep(60);
        var recorder = new SessionRecorder(store, ACC, SID, e -> { });

        turns.watchStall(recorder, ACC, SID);
        turns.watchStall(recorder, ACC, SID);
        turns.watchStall(recorder, ACC, SID);

        assertEquals(1, store.events(ACC, SID).stream()
            .filter(e -> "turn_stalled".equals(e.type())).count());
    }

    /** 恢复进展后再次卡住，要能再提示一次（否则卡第二次就没人知道）。 */
    @Test
    void newProgressRearmsTheWatchdog(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = runner(store, 30);
        store.heartbeat(ACC, SID);
        progress(store, 1);
        Thread.sleep(60);
        var recorder = new SessionRecorder(store, ACC, SID, e -> { });
        turns.watchStall(recorder, ACC, SID);

        progress(store, 100);                     // 有新进展 → 重新武装（seq 要避开 recorder 分配的）
        turns.watchStall(recorder, ACC, SID);          // 刚有进展，不该报
        Thread.sleep(60);
        turns.watchStall(recorder, ACC, SID);          // 又静默了 → 再报

        assertEquals(2, store.events(ACC, SID).stream()
            .filter(e -> "turn_stalled".equals(e.type())).count());
    }

    /** 关掉看门狗（stallMs<=0）时什么都不发。 */
    @Test
    void disabledWatchdogStaysSilent(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = runner(store, 0);
        store.heartbeat(ACC, SID);
        progress(store, 1);
        Thread.sleep(60);

        turns.watchStall(new SessionRecorder(store, ACC, SID, e -> { }), ACC, SID);

        assertTrue(store.events(ACC, SID).stream()
            .noneMatch(e -> "turn_stalled".equals(e.type())));
    }
}
