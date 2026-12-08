package com.jujin.agent.harness.loop;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.harness.session.SessionHub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 心跳调度器**必须有人关**，而且关得掉。
 *
 * <p>缺陷形态（2026-11-09 审计 P1-6 / D15）：{@code TurnRunner.heartbeat} 是
 * 一个常驻的定时线程池，`TurnRunner` 是单例，全项目**没有任何地方关过它**。
 * 线程是 daemon，所以进程退出不会卡；代价是进程内重新建容器（测试、嵌入式）时
 * 每个实例都留一个线程，而且它还会继续给已关闭的会话写心跳。
 *
 * <p>现在 `TurnRunner` 实现 {@link AutoCloseable}：容器对单例的 AutoCloseable 会在
 * close 时调用它（{@code Shutdown.drainPhase}），不需要谁专门记得。
 */
class TurnRunnerLifecycleTest {

    private static final String SID = "s-lifecycle";

    /**
     * 当前存活的 {@code turn-heartbeat} 线程数。
     *
     * <p>**按数量而不是按"有没有"判断**：同一 JVM 里别的测试可能留下自己的
     * TurnRunner，只看"是否存在"会被它们的线程带偏（实测：单跑绿、全量跑红）。
     */
    private static long heartbeatThreads() {
        return Thread.getAllStackTraces().keySet().stream()
            .filter(t -> "turn-heartbeat".equals(t.getName()) && t.isAlive())
            .count();
    }

    /** 等到数量回落到期望值（池的 shutdown 是异步的，给它一点时间）。 */
    private static boolean awaitCount(long expected, long millis) throws InterruptedException {
        var deadline = Instant.now().plus(Duration.ofMillis(millis));
        while (Instant.now().isBefore(deadline)) {
            if (heartbeatThreads() <= expected) return true;
            Thread.sleep(20);
        }
        return heartbeatThreads() <= expected;
    }

    @Test
    void closeStopsTheHeartbeatThread(@TempDir Path dir) throws Exception {
        long baseline = heartbeatThreads();
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = new TurnRunner(store, new SessionHub(store));

        // 跑一轮，让调度器真正起线程（懒启动）
        var r = turns.run(AccountContext.LOCAL_ID, SID, ctx -> "ok",
            results -> List.<String>of());
        assertTrue(r.ok(), "这一轮应正常结束");

        turns.close();

        assertTrue(awaitCount(baseline, 2000),
            "close() 之后这个实例的心跳线程必须退出（基线 " + baseline
                + "，实际 " + heartbeatThreads() + "）");
    }

    /**
     * 机制本身：容器只对**单例的 AutoCloseable** 调 close。
     * 去掉这个接口，所有"归位"都会静默失效（没有编译错误、没有测试变红）。
     */
    @Test
    void runnerIsAutoCloseableSoTheContainerOwnsIt() {
        assertTrue(AutoCloseable.class.isAssignableFrom(TurnRunner.class),
            "TurnRunner 必须是 AutoCloseable —— 容器靠它关心跳调度器");
    }

    @Test
    void closeIsIdempotent(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = new TurnRunner(store, new SessionHub(store));
        assertDoesNotThrow(turns::close);
        assertDoesNotThrow(turns::close, "重复 close 不该抛（容器 drain 可能重入）");
    }

    // ── 用户停止 ────────────────────────────────────────────

    /**
     * 被停止的一轮：**状态是 IDLE，不是 FAILED**，结果里带 {@code aborted}。
     *
     * <p>把它记成故障，"我停的"和"它挂了"在会话列表里就长得一模一样；
     * 记成正常结束，客户端会以为模型自己说完了。
     */
    @Test
    void stoppedTurnEndsIdleAndIsMarkedAborted(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = new TurnRunner(store, new SessionHub(store));

        var r = turns.run(AccountContext.LOCAL_ID, SID, ctx -> {
            turns.cancel(AccountContext.LOCAL_ID, SID);          // 用户按停止
            return "半截回答";
        }, null);

        assertTrue(r.stoppedByUser(), "结果要说明这一轮是被停的");
        assertTrue(r.ok(), "主动停止不是失败");
        assertEquals(SessionStore.TurnState.IDLE, store.turnState(AccountContext.LOCAL_ID, SID),
            "停止之后会话应回到可交互状态，而不是 FAILED");
        assertTrue(store.violations(AccountContext.LOCAL_ID, SID).isEmpty(),
            "停止的流也要自洽: " + store.violations(AccountContext.LOCAL_ID, SID));
    }

    /** 没被停止的轮次不能被误标。 */
    @Test
    void normalTurnIsNotMarkedAborted(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = new TurnRunner(store, new SessionHub(store));

        var r = turns.run(AccountContext.LOCAL_ID, SID, ctx -> "ok", null);

        assertFalse(r.stoppedByUser());
    }

    /** 上一轮的停止标记不能漏到下一轮（否则停过一次之后就永远"被停止"）。 */
    @Test
    void cancelFlagDoesNotLeakIntoTheNextTurn(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = new TurnRunner(store, new SessionHub(store));

        turns.run(AccountContext.LOCAL_ID, SID, ctx -> { turns.cancel(AccountContext.LOCAL_ID, SID); return "x"; }, null);
        var second = turns.run(AccountContext.LOCAL_ID, SID, ctx -> "ok", null);

        assertFalse(second.stoppedByUser(), "新的一轮不该继承上一轮的停止");
        assertFalse(turns.isCancelled(AccountContext.LOCAL_ID, SID), "上一轮的停止标记应在新一轮开始时已清掉");
    }
}
