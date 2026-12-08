package com.jujin.agent.local.adapters.session;

import com.jujin.agent.session.*;

import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.runtime.core.StopReason;
import com.jujin.agent.runtime.core.ToolStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 记录器 —— 把循环接到会话上。
 *
 * <p>三条核心性质：**seq 续接**（恢复会话不能重号）、**状态与事件同源**（能回放）、
 * **记录失败不影响对话**。
 */
class SessionRecorderTest {

    private static final String ACC = "local";
    private static final String SID = "s1";

    @Test
    void sinkWritesEventsWithMonotonicSeq(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        var rec = new SessionRecorder(store, ACC, SID);
        var sink = rec.sink();

        sink.accept(new AgentEvent.TurnStarted(1));
        sink.accept(new AgentEvent.ToolStarted(1, "c1", "get_quote"));
        sink.accept(new AgentEvent.ToolFinished(1, "c1", "get_quote", true, 12, null,
            ToolStatus.OK, 0, 0));
        sink.accept(new AgentEvent.Finished(StopReason.MODEL_DONE, 1, 1, 0));

        var events = store.events(ACC, SID);
        assertEquals(4, events.size());
        assertEquals(List.of(1L, 2L, 3L, 4L), events.stream().map(e -> e.seq()).toList());
        assertEquals("tool_finished", events.get(2).type());
        assertEquals("get_quote", events.get(2).data().get("tool"));
        assertEquals(12L, ((Number) events.get(2).data().get("elapsedMs")).longValue());
    }

    /**
     * 同一会话并存多个 recorder 时，seq 必须由会话统一分配。
     *
     * <p>修复的真实缺陷：同步聊天自建一个 recorder 写消息、TurnRunner 另建一个写进度、
     * 异步路径末尾又用旧 recorder 写 assistant —— 三个 recorder 各自从同一个 lastEvent
     * 起算 → **seq 重复**，而 SSE 的 `after=seq` 续传依赖单调，重复即永久漏事件。
     */
    @Test
    void seqIsAllocatedPerSessionNotPerRecorder(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        var turnRecorder = new SessionRecorder(store, ACC, SID);   // 进度事件
        var chatRecorder = new SessionRecorder(store, ACC, SID);   // 消息事件

        turnRecorder.sink().accept(new AgentEvent.TurnStarted(1));
        chatRecorder.sink().accept(new AgentEvent.TurnStarted(2));
        turnRecorder.sink().accept(new AgentEvent.ModelResponded(1, 0, true, List.of()));
        chatRecorder.sink().accept(new AgentEvent.ModelResponded(2, 0, true, List.of()));

        var seqs = store.events(ACC, SID).stream().map(e -> e.seq()).toList();
        assertEquals(List.of(1L, 2L, 3L, 4L), seqs, "两个 recorder 必须共用会话级 seq，不得重号");
        assertEquals(4, turnRecorder.currentSeq());
        assertEquals(4, chatRecorder.currentSeq());
    }

    /** 恢复已有会话：seq 必须接着上次走，否则重连方判断漏包会永远错。 */
    @Test
    void seqContinuesOnResume(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        var first = new SessionRecorder(store, ACC, SID);
        first.sink().accept(new AgentEvent.TurnStarted(1));
        first.sink().accept(new AgentEvent.ModelResponded(1, 0, true, List.of()));
        assertEquals(2, first.currentSeq());

        var resumed = new SessionRecorder(store, ACC, SID);
        assertEquals(2, resumed.currentSeq(), "续接自上次最大 seq");
        resumed.sink().accept(new AgentEvent.TurnStarted(2));

        var seqs = store.events(ACC, SID).stream().map(e -> e.seq()).toList();
        assertEquals(List.of(1L, 2L, 3L), seqs, "不得重号");
    }

    @Test
    void turnStateTransitionsAreRecorded(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        var rec = new SessionRecorder(store, ACC, SID);

        rec.beginTurn();
        assertEquals(SessionStore.TurnState.RUNNING, rec.turnState());
        assertTrue(rec.state(60_000).live(), "运行中应活跃");

        rec.endTurn();
        assertEquals(SessionStore.TurnState.IDLE, rec.turnState());
        assertFalse(rec.state(60_000).live(), "收尾后不活跃");
    }

    /** 挂起 → 跨进程存活 → 恢复。这是"中间问用户一句"的完整生命周期。 */
    @Test
    void awaitingUserSurvivesReopenAndCanResume(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        var rec = new SessionRecorder(store, ACC, SID);
        rec.beginTurn();
        rec.awaitUser();

        var reopened = new SessionStore(new FileSessionRepository(dir));
        assertEquals(SessionStore.TurnState.AWAITING_USER,
            reopened.turnState(ACC, SID), "挂起态必须跨进程存活");

        var resumed = new SessionRecorder(reopened, ACC, SID);
        assertEquals(SessionStore.TurnState.AWAITING_USER, resumed.turnState());
        resumed.resume();
        assertEquals(SessionStore.TurnState.RUNNING, resumed.turnState());
    }

    @Test
    void stateEventsAreInTheLogSoTheyCanBeReplayed(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        var rec = new SessionRecorder(store, ACC, SID);
        rec.awaitUser();

        var stateEvents = rec.history().stream().filter(e -> "turn_state".equals(e.type())).toList();
        assertEquals(1, stateEvents.size());
        assertEquals("AWAITING_USER", stateEvents.get(0).data().get("state"));
    }

    /** 记录失败不能让对话失败 —— 用一个坏掉的 store 验证。 */
    @Test
    void recordingFailureDoesNotThrow(@TempDir Path dir) throws Exception {
        // 用真实故障而不是 mock：把 homeDir 指到一个**普通文件**上，
        // 于是 sessions 目录建不出来，写盘必然失败。
        Path blocked = dir.resolve("blocked");
        java.nio.file.Files.writeString(blocked, "not a directory");
        var broken = new SessionStore(new FileSessionRepository(blocked));
        var rec = new SessionRecorder(broken, ACC, SID);
        assertDoesNotThrow(() -> {
            rec.sink().accept(new AgentEvent.TurnStarted(1));
            rec.beginTurn();
            rec.awaitUser();
        });
    }

    /** 并行工具会从多线程发事件 —— seq 不得重复。 */
    @Test
    void concurrentEventsGetUniqueSeq(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        var rec = new SessionRecorder(store, ACC, SID);
        var sink = rec.sink();

        int threads = 6, per = 30;
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
        for (int t = 0; t < threads; t++) {
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < per; i++) sink.accept(new AgentEvent.TurnStarted(1));
                return null;
            }));
        }
        start.countDown();
        for (var f : futures) f.get();
        pool.shutdownNow();

        var seqs = store.events(ACC, SID).stream().map(e -> e.seq()).toList();
        assertEquals(threads * per, seqs.size(), "事件条数");
        assertEquals(seqs.size(), seqs.stream().distinct().count(), "seq 必须唯一");
    }

    @Test
    void heartbeatOnlyOnActivity(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        var rec = new SessionRecorder(store, ACC, SID);
        assertFalse(rec.state(60_000).live(), "没有任何活动就不该活跃");

        rec.beginTurn();
        assertTrue(rec.state(60_000).live());
    }
    @Test
    void turnIdIsStampedOnEveryEventAndHistoryProjection(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        var rec = new SessionRecorder(store, ACC, SID, null, "t_demo");
        assertEquals("t_demo", rec.turnId());

        rec.beginTurn();
        rec.sink().accept(new AgentEvent.TurnStarted(1));
        rec.progress("tool_started", java.util.Map.of("tool", "get_quote"));
        rec.message("user", "问题");
        rec.assistantStatus(true, "MODEL_DONE", "ANSWER");
        rec.endTurn();

        var events = store.events(ACC, SID);
        assertEquals(6, events.size());
        assertTrue(events.stream().allMatch(e -> "t_demo".equals(e.data().get("turnId"))),
            "本轮所有事件都必须带同一个 turnId: " + events);
        var messages = store.messages(ACC, SID);
        assertEquals(1, messages.size());
        assertEquals("t_demo", messages.get(0).turnId());
    }

    @Test
    void noTurnIdMeansNoFakeField(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        new SessionRecorder(store, ACC, SID).message("user", "无轮次");
        assertFalse(store.events(ACC, SID).get(0).data().containsKey("turnId"),
            "未绑定轮次的记录器不应凭空生成 turnId");
    }

}
