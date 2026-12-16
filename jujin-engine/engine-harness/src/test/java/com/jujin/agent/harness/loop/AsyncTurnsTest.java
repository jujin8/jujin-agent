package com.jujin.agent.harness.loop;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.harness.session.SessionHub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 异步一轮 —— **提交即返回**，且"忙"与"错"要分清。
 *
 * <p>核心要求：提交调用不能阻塞在任务执行上；并发满时要**明确拒绝**而不是排队
 * （排队会让用户"点了没反应"，几十秒后才开始 —— 比报忙更糟）。
 */
class AsyncTurnsTest {

    private static final String ACC = "local";
    private static final String SID = "s1";

    private static AsyncTurns async(Path dir, SessionStore store) {
        var turns = new TurnRunner(store, new SessionHub(store));
        return new AsyncTurns(turns);
    }

    /** 提交必须**立刻**返回，不等任务跑完。 */
    @Test
    void submitReturnsImmediately(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var async = async(dir, store);
        var gate = new CountDownLatch(1);

        long t0 = System.currentTimeMillis();
        var accepted = async.submit(ACC, SID, ctx -> {
            try {
                gate.await(2, TimeUnit.SECONDS);   // 故意卡住
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "done";
        }, null);
        long elapsed = System.currentTimeMillis() - t0;

        assertTrue(accepted.accepted());
        assertTrue(elapsed < 500, "提交应立刻返回，实耗 " + elapsed + "ms");
        assertTrue(async.isRunning(ACC, SID), "任务应已在跑");

        gate.countDown();
        for (int i = 0; i < 100 && async.isRunning(ACC, SID); i++) Thread.sleep(20);
        assertFalse(async.isRunning(ACC, SID), "跑完应释放");
        async.shutdown();
    }

    /** 同一会话重复提交要拒 —— 两轮并行会把上下文搅乱。 */
    @Test
    void duplicateSessionIsRejected(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var async = async(dir, store);
        var gate = new CountDownLatch(1);

        assertTrue(async.submit(ACC, SID, ctx -> {
            gate.await(2, TimeUnit.SECONDS);
            return "x";
        }, null).accepted());

        var second = async.submit(ACC, SID, ctx -> "y", null);
        assertFalse(second.accepted());
        assertTrue(second.reason().contains("已有任务在跑"), second.reason());

        gate.countDown();
        for (int i = 0; i < 100 && async.isRunning(ACC, SID); i++) Thread.sleep(20);
        async.shutdown();
    }

    /** 并发满 → 拒绝并说清"忙"，不是抛 500。 */
    @Test
    void poolFullRejectsWithBusyReason(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var async = async(dir, store);
        var gate = new CountDownLatch(1);
        var holds = new AtomicInteger();

        // 占满并发 + 队列（每个任务都卡住）
        for (int i = 0; i < AsyncTurns.MAX_CONCURRENT + AsyncTurns.QUEUE; i++) {
            var r = async.submit(ACC, "s" + i, ctx -> {
                holds.incrementAndGet();
                gate.await(3, TimeUnit.SECONDS);
                return "x";
            }, null);
            if (!r.accepted()) break;
        }
        // 再提交必然被拒
        var rejected = async.submit(ACC, "overflow", ctx -> "x", null);
        assertFalse(rejected.accepted());
        assertTrue(rejected.reason().contains("并发已满"), rejected.reason());

        gate.countDown();
        Thread.sleep(300);
        async.shutdown();
    }

    @Test
    void interruptDelegatesToRunner(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var async = async(dir, store);
        assertTrue(async.interrupt(ACC, SID));
        assertFalse(async.interrupt(ACC, null));
        async.shutdown();
    }

    /** 任务失败不影响后续提交（线程池不该被一个异常拖死）。 */
    @Test
    void failedTaskDoesNotPoisonPool(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var async = async(dir, store);

        assertTrue(async.submit(ACC, SID, ctx -> {
            throw new IllegalStateException("boom");
        }, null).accepted());

        for (int i = 0; i < 100 && async.isRunning(ACC, SID); i++) Thread.sleep(20);

        assertTrue(async.submit(ACC, SID, ctx -> "ok", null).accepted(), "后续提交应仍可用");
        Thread.sleep(200);
        async.shutdown();
    }

    @Test
    void afterCleanupRunsAfterRunningReleasedAndCanSubmitAgain(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var async = async(dir, store);
        var cleaned = new CountDownLatch(1);
        var secondRan = new CountDownLatch(1);
        var runningDuringCleanup = new java.util.concurrent.atomic.AtomicBoolean(true);
        var resubmitRejected = new java.util.concurrent.atomic.AtomicBoolean(false);

        assertTrue(async.submit(ACC, SID, ctx -> "first", null, null,
            () -> { },
            () -> {
                runningDuringCleanup.set(async.isRunning(ACC, SID));
                var again = async.submit(ACC, SID, ctx -> {
                    secondRan.countDown();
                    return "second";
                }, null);
                resubmitRejected.set(!again.accepted());
                cleaned.countDown();
            }).accepted());

        assertTrue(cleaned.await(2, TimeUnit.SECONDS), "afterCleanup 应执行");
        assertFalse(runningDuringCleanup.get(), "afterCleanup 必须在 running 登记移除后运行");
        assertFalse(resubmitRejected.get(), "收尾后应能立即再次提交同一会话");
        assertTrue(secondRan.await(2, TimeUnit.SECONDS), "二次提交应真正执行");
        async.shutdown();
    }

    @Test
    void missingSessionIdIsRejected(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var async = async(dir, store);
        assertFalse(async.submit(ACC, null, ctx -> "x", null).accepted());
        async.shutdown();
    }
}
