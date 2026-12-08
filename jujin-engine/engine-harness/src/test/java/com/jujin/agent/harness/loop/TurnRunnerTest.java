package com.jujin.agent.harness.loop;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.harness.session.SessionHub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 一轮的执行保证 —— **返回时状态一定不是 RUNNING**。
 *
 * <p>这条保证的理由很具体：状态停在 RUNNING 意味着前端一直在转圈，
 * 而且下次进入该会话时还会以为上一轮没结束。异常路径最容易泄漏这个状态，
 * 所以每条失败分支都要有测试。
 */
class TurnRunnerTest {

    private static final String ACC = "local";
    private static final String SID = "s1";

    private static SessionStore store(Path dir) {
        return new SessionStore(new InMemorySessionRepository(dir.toString()));
    }

    private static TurnRunner runner(Path dir) {
        var store = store(dir);
        return new TurnRunner(store, new SessionHub(store));
    }

    @Test
    void successfulTurnEndsIdle(@TempDir Path dir) {
        var store = store(dir);
        var runner = new TurnRunner(store, new SessionHub(store));

        var result = runner.run(ACC, SID, ctx -> "答案", null);

        assertTrue(result.ok(), result.error());
        assertEquals(0, result.elapsedMs() >= 0 ? 0 : 1);
        assertEquals(SessionStore.TurnState.IDLE, store.turnState(ACC, SID), "正常结束回到 IDLE");
        assertFalse(store.live(ACC, SID, 60_000), "收尾后不活跃");
    }

    /**
     * 业务失败（body 正常返回、但返回值表明模型失败）也必须收尾为失败。
     *
     * <p>修复的缺陷：旧实现只看异常，于是 MODEL_ERROR / 触顶这类失败被当作"正常结束"——
     * 前端看到 IDLE、定时任务以为跑过，属于静默失败。
     */
    @Test
    void businessFailureMarksTurnFailed(@TempDir Path dir) {
        var store = store(dir);
        var runner = new TurnRunner(store, new SessionHub(store));

        var result = runner.run(ACC, SID, ctx -> "半截答案", null,
            v -> "模型调用失败");

        assertFalse(result.ok(), "业务失败必须体现在 Result.error 上");
        assertEquals("模型调用失败", result.error());
        assertEquals(SessionStore.TurnState.IDLE, store.turnState(ACC, SID),
            "失败也要收尾，不能停在 RUNNING");
        var failed = store.events(ACC, SID).stream()
            .filter(e -> "turn_state".equals(e.type()))
            .filter(e -> e.data().get("error") != null)
            .findFirst();
        assertTrue(failed.isPresent(), "失败原因必须写进事件流（否则回放看不到）");
        assertEquals("模型调用失败", failed.get().data().get("error"));
    }

    /** 业务失败时不得再判成"挂起等用户"。 */
    @Test
    void businessFailureDoesNotMarkAwaiting(@TempDir Path dir) {
        var store = store(dir);
        var runner = new TurnRunner(store, new SessionHub(store));

        var result = runner.run(ACC, SID, ctx -> "x", v -> java.util.List.of("save_report"),
            v -> "模型调用失败");

        assertFalse(result.ok());
        assertFalse(result.awaitingUser(), "失败 ≠ 等用户");
        assertEquals(SessionStore.TurnState.IDLE, store.turnState(ACC, SID));
    }

    /** 异常路径：状态必须回到 IDLE，不能停在 RUNNING。 */
    @Test
    void failingTurnStillEndsIdle(@TempDir Path dir) {
        var store = store(dir);
        var runner = new TurnRunner(store, new SessionHub(store));

        var result = runner.run(ACC, SID, ctx -> {
            throw new IllegalStateException("上游 503");
        }, null);

        assertFalse(result.ok());
        assertEquals("上游 503", result.error());
        assertEquals(SessionStore.TurnState.IDLE, store.turnState(ACC, SID),
            "**失败也必须收尾** —— 停在 RUNNING 会让前端永远转圈");
    }

    /** 挂起：状态停在 AWAITING_USER（不是 IDLE）。 */
    @Test
    void awaitingTurnStaysAwaiting(@TempDir Path dir) {
        var store = store(dir);
        var runner = new TurnRunner(store, new SessionHub(store));

        var result = runner.run(ACC, SID, ctx -> "报告已生成，要存档吗？", text -> java.util.List.of("save_report"));

        assertTrue(result.ok());
        assertTrue(result.awaitingUser());
        assertEquals(SessionStore.TurnState.AWAITING_USER, store.turnState(ACC, SID),
            "挂起态必须保留 —— 用户下一轮回答才能接上");

        // 跨进程存活
        assertEquals(SessionStore.TurnState.AWAITING_USER,
            new SessionStore(new InMemorySessionRepository(dir.toString())).turnState(ACC, SID));
    }

    @Test
    void nonAwaitingPredicateEndsIdle(@TempDir Path dir) {
        var store = store(dir);
        var runner = new TurnRunner(store, new SessionHub(store));

        runner.run(ACC, SID, ctx -> "普通回答", text -> java.util.List.of());
        assertEquals(SessionStore.TurnState.IDLE, store.turnState(ACC, SID));
    }

    /** 异常时即使判定了挂起，也不能真的挂起（那一轮没成功，谈不上等用户）。 */
    @Test
    void failureOverridesAwaiting(@TempDir Path dir) {
        var store = store(dir);
        var runner = new TurnRunner(store, new SessionHub(store));

        var result = runner.run(ACC, SID, ctx -> {
            throw new IllegalStateException("失败");
        }, text -> java.util.List.of("save_report"));

        assertFalse(result.ok());
        assertFalse(result.awaitingUser());
        assertEquals(SessionStore.TurnState.IDLE, store.turnState(ACC, SID));
    }

    // ── 取消 ────────────────────────────────────────────────

    /**
     * 不同账户的同一个 sessionId 是两把不同的会话锁。
     *
     * <p>旧实现只按 sessionId 做 key，B 账户会在 A 账户跑着时被误判为 BUSY；
     * 这里让 A 卡住，B 必须能正常跑完，然后 A 再收尾。
     */
    @Test
    void differentAccountsSameSessionDoNotShareTurnGate(@TempDir Path dir) throws Exception {
        var runner = runner(dir);
        var aStarted = new CountDownLatch(1);
        var releaseA = new CountDownLatch(1);

        var a = CompletableFuture.supplyAsync(() -> runner.run("acc-a", SID, ctx -> {
            aStarted.countDown();
            try {
                releaseA.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "A";
        }, null));

        assertTrue(aStarted.await(2, TimeUnit.SECONDS), "A 账户应先进入 body");
        var b = runner.run("acc-b", SID, ctx -> "B", null);
        assertTrue(b.ok(), "B 账户不能因为 A 同 sessionId 就被判忙：" + b.error());

        releaseA.countDown();
        assertTrue(a.get(3, TimeUnit.SECONDS).ok(), "A 账户也应正常结束");
    }

    @Test
    void cancelIsVisibleToBody(@TempDir Path dir) {
        var runner = runner(dir);
        var seen = new AtomicReference<Boolean>();

        runner.run(ACC, SID, ctx -> {
            // 模拟：另一线程请求取消
            runner.cancel(ACC, SID);
            seen.set(ctx.cancelled());
            return "done";
        }, null);

        assertEquals(Boolean.TRUE, seen.get(), "body 必须能查到取消标记");
    }

    @Test
    void cancelFlagIsClearedAfterTurn(@TempDir Path dir) {
        var runner = runner(dir);
        runner.cancel(ACC, SID);
        assertTrue(runner.isCancelled(ACC, SID));

        runner.run(ACC, SID, ctx -> "x", null);

        assertFalse(runner.isCancelled(ACC, SID), "上一轮的取消不该影响下一轮");
        assertEquals(0, runner.cancellingCount());
    }

    @Test
    void cancelOfUnknownSessionIsNoOp() {
        var runner = new TurnRunner(store(java.nio.file.Paths.get(
            System.getProperty("java.io.tmpdir"))), null);
        assertDoesNotThrow(() -> runner.cancel(ACC, null));
        assertFalse(runner.isCancelled(ACC, null));
    }

    // ── 事件与心跳 ──────────────────────────────────────────

    @Test
    void turnStateEventsAreRecorded(@TempDir Path dir) {
        var store = store(dir);
        var runner = new TurnRunner(store, new SessionHub(store));

        var result = runner.run(ACC, SID, ctx -> "x", null);

        var stateEvents = store.events(ACC, SID).stream()
            .filter(e -> "turn_state".equals(e.type())).toList();
        assertEquals(2, stateEvents.size(), "开始与结束各一条");
        assertEquals("RUNNING", stateEvents.get(0).data().get("state"));
        assertEquals("IDLE", stateEvents.get(1).data().get("state"));
        assertTrue(result.eventCount() >= 2, "结果里带事件增量: " + result.eventCount());
    }

    /** 跑的过程中应是 live（心跳/运行态）；长任务靠定时心跳保活。 */
    @Test
    void sessionIsLiveDuringRun(@TempDir Path dir) throws Exception {
        var store = store(dir);
        var runner = new TurnRunner(store, new SessionHub(store));

        var during = new AtomicReference<Boolean>();
        runner.run(ACC, SID, ctx -> {
            during.set(store.live(ACC, SID, 60_000));
            return "x";
        }, null);

        assertEquals(Boolean.TRUE, during.get(), "执行期间应活跃");
    }

    @Test
    void contextExposesIds(@TempDir Path dir) {
        var runner = runner(dir);
        var seen = new AtomicReference<String>();
        runner.run(ACC, SID, ctx -> {
            seen.set(ctx.accountId() + "|" + ctx.sessionId());
            return "x";
        }, null);
        assertEquals("local|s1", seen.get());
    }
}
