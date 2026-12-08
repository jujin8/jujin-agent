package com.jujin.agent.harness.loop;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.harness.session.SessionHub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **同一会话同时只能跑一轮** —— 这条以前只在异步入口成立。
 *
 * <p>缺陷（2026-11-09 对照 solon 的 admission/lease 设计后发现）：
 * {@code AsyncTurns} 用内存集合挡住异步重复提交，但**同步聊天入口没有任何守卫**：
 * 两个并发的 `POST /api/chat` 会同时跑同一会话（而且 `Sessions.main()` 是固定会话 id，
 * 任何两个客户端都会撞）。后果是事件交错、`turn_state` 两边各写一次，
 * 先收尾的那一轮把另一轮刚写的 RUNNING 覆盖成 IDLE。
 *
 * <p>现在闸在 {@link TurnRunner} 里 —— 同步、异步、定时任务共用同一个入口，
 * 谁也别想绕过去。抢不到闸的那一轮**连 beginTurn 都不写**。
 */
class TurnRunnerConcurrencyTest {

    private static final String ACC = AccountContext.LOCAL_ID;

    private static TurnRunner runner(SessionStore store) {
        return new TurnRunner(store, new SessionHub(store));
    }

    /** 第二轮在第二轮卡住期间进来：必须被拒，且不得改动会话状态。 */
    @Test
    void secondTurnOnSameSessionIsRejectedWhileFirstRuns(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = runner(store);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        var slow = new Thread(() -> turns.run(ACC, "s1", ctx -> {
            started.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS), "慢轮应被放行");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "slow";
        }, null));
        slow.start();
        assertTrue(started.await(5, TimeUnit.SECONDS), "第一轮应已开始");

        var second = turns.run(ACC, "s1", ctx -> "fast", null);

        assertFalse(second.ok(), "同一会话的第二轮必须被拒");
        assertEquals(RejectReason.BUSY, second.reason(), "拒绝原因要是结构化的 BUSY");
        assertTrue(second.busy());
        assertEquals(SessionStore.TurnState.RUNNING, store.storedTurnState(ACC, "s1"),
            "被拒的一轮不得改动会话状态");

        release.countDown();
        slow.join(5000);
        assertFalse(slow.isAlive(), "第一轮应正常结束");
    }

    /** 不同会话互不影响（不是全局串行）。 */
    @Test
    void differentSessionsRunConcurrently(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = runner(store);
        var bothIn = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var failures = new AtomicInteger();

        Runnable body = () -> {
            var r = turns.run(ACC, Thread.currentThread().getName(), ctx -> {
                bothIn.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "ok";
            }, null);
            if (!r.ok()) failures.incrementAndGet();
        };
        var a = new Thread(body, "sess-a");
        var b = new Thread(body, "sess-b");
        a.start(); b.start();

        assertTrue(bothIn.await(5, TimeUnit.SECONDS), "两个会话应能同时进入");
        release.countDown();
        a.join(5000); b.join(5000);
        assertEquals(0, failures.get());
    }

    /** 顺序执行不受影响：闸必须放得掉（否则会话永久卡住）。 */
    @Test
    void gateIsReleasedAfterEachTurn(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = runner(store);

        for (int i = 0; i < 3; i++) {
            var r = turns.run(ACC, "s1", ctx -> "ok", null);
            assertTrue(r.ok(), "第 " + (i + 1) + " 轮应成功（闸没放掉就会 BUSY）");
            assertEquals(SessionStore.TurnState.IDLE, store.storedTurnState(ACC, "s1"));
        }
    }

    /** 抛异常的一轮也必须放闸，否则一次失败就把会话钉死。 */
    @Test
    void gateIsReleasedWhenBodyThrows(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = runner(store);

        var failed = turns.run(ACC, "s1", ctx -> {
            throw new IllegalStateException("爆了");
        }, null);
        assertFalse(failed.ok());

        var next = turns.run(ACC, "s1", ctx -> "ok", null);
        assertTrue(next.ok(), "异常轮之后闸必须已释放");
    }

    /**
     * 程序触发的轮次（定时任务）忙时**不排队** —— 它有自己的重试节奏，
     * 替它排队只会让同一任务在队列里堆叠。所以原因必须是 NOT_DEFERRABLE，
     * 客户端/调度器据此判断"别重试"，而不是 BUSY 的"稍后再试"。
     */
    @Test
    void programTurnIsRejectedAsNotDeferrable(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = runner(store);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        var slow = new Thread(() -> turns.run(ACC, "s1", ctx -> {
            started.countDown();
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "slow";
        }, null));
        slow.start();
        assertTrue(started.await(5, TimeUnit.SECONDS));

        var program = turns.run(ACC, "s1", ctx -> "cron", null, null,
            TurnRunner.Kind.PROGRAM);

        assertEquals(RejectReason.NOT_DEFERRABLE, program.reason(),
            "程序轮次被拒要给 NOT_DEFERRABLE，不能混成 BUSY");
        assertFalse(program.busy(), "NOT_DEFERRABLE 不是「稍后重试」的那种忙");

        release.countDown();
        slow.join(5000);
    }

    /** 被拒的一轮不产生任何事件（用户会看到"什么都没发生"，而不是半轮）。 */
    @Test
    void rejectedTurnWritesNoEvents(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = runner(store);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        var slow = new Thread(() -> turns.run(ACC, "s1", ctx -> {
            started.countDown();
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "slow";
        }, null));
        slow.start();
        assertTrue(started.await(5, TimeUnit.SECONDS));

        int before = store.events(ACC, "s1").size();
        turns.run(ACC, "s1", ctx -> "x", null);
        assertEquals(before, store.events(ACC, "s1").size(), "被拒的一轮不该写事件");

        release.countDown();
        slow.join(5000);
    }
}
