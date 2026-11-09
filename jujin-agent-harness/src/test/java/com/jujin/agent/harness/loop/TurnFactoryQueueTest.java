package com.jujin.agent.harness.loop;

import com.jujin.agent.data.AccountContext;
import com.jujin.agent.data.session.SessionStore;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.agent.AgentTurn;
import com.jujin.agent.harness.approval.ApprovalGrants;
import com.jujin.agent.harness.session.SessionHub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 忙的时候**接着收**，跑完自动补上。
 *
 * <p>没有队列时用户连发两条，第二条被 429 丢掉 —— 但"等一下，还有个条件"是最常见的说法。
 * 现在：会话忙 → 消息进队列（HTTP 202 + 排队位置），跑完当前这一轮的那个线程继续取队头，
 * 同一执行线串行，不另起调度器。
 */
class TurnFactoryQueueTest {

    private static final String ACC = AccountContext.LOCAL_ID;

    private static TurnFactory factory(SessionStore store, TurnQueue queue) {
        var turns = new TurnRunner(store, new SessionHub(store));
        var async = new AsyncTurns(turns);
        // 空能力池 → 每轮都会失败，但"失败"不影响队列语义的验证；
        // 这里只需要它真的跑完一轮（RUNNING → IDLE）
        var agentTurn = new AgentTurn(new AbilityCatalog(List.of()), null);
        return new TurnFactory(turns, async, agentTurn, new ApprovalGrants(), store, queue);
    }

    /** 等后台把当前轮和队列都跑完，避免 TempDir 清理与后台线程打架。 */
    private static void awaitSettled(SessionStore store, TurnQueue queue, String sessionId) {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (queue.size(sessionId) == 0
                && store.storedTurnState(ACC, sessionId) == SessionStore.TurnState.IDLE) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Test
    void secondMessageIsQueuedInsteadOfRejected(@TempDir Path dir) throws Exception {
        var store = new SessionStore(dir);
        var queue = new TurnQueue();
        var f = factory(store, queue);

        // 第一轮：起跑后立刻返回（异步），此时会话处于忙态
        var first = f.submitInteractive(AccountContext.local(), "s1", "第一条", false);
        assertTrue(first.accepted(), "第一条应被受理");

        // 第一轮还没跑完时提第二条 → 进队列，而不是被拒
        var second = f.submitInteractive(AccountContext.local(), "s1", "第二条", false);
        assertTrue(second.accepted(), "第二条应被**受理**（排队），而不是拒绝");
        assertTrue(second.reason() != null && second.reason().startsWith("queued("),
            "第二个结果要说明是排队: " + second.reason());

        awaitSettled(store, queue, "s1");
    }

    /**
     * 队列满时仍然明确拒绝（不能无界堆积）。
     *
     * <p>直接测入队判定，不跑完整一轮：整轮路径里后台线程与 TempDir 清理会打架，
     * 而这里要钉的只是"满了怎么办"这一个决定。
     */
    @Test
    void queueOverflowIsRejected() {
        var queue = new TurnQueue();
        for (int i = 0; i < TurnQueue.MAX_PER_SESSION; i++) {
            assertTrue(queue.offer(new TurnQueue.Item(ACC, "s2", "填充" + i, false)) > 0);
        }

        var overflow = TurnFactory.enqueue(queue,
            new TurnQueue.Item(ACC, "s2", "溢出", false));

        assertFalse(overflow.accepted(), "队列满了要明确拒绝");
        assertEquals(AsyncTurns.Accepted.Kind.POOL_FULL, overflow.kind());
    }

    /** 跑完一轮后，排队的消息会被**同一个线程**接着跑掉。 */
    @Test
    void queuedTurnRunsAfterCurrentOneFinishes(@TempDir Path dir) throws Exception {
        var store = new SessionStore(dir);
        var queue = new TurnQueue();
        var f = factory(store, queue);

        f.submitInteractive(AccountContext.local(), "s3", "第一条", false);
        f.submitInteractive(AccountContext.local(), "s3", "第二条", false);

        awaitSettled(store, queue, "s3");

        var userMessages = store.events(ACC, "s3").stream()
            .filter(e -> "message".equals(e.type()))
            .filter(e -> "user".equals(String.valueOf(e.data().get("role"))))
            .map(e -> String.valueOf(e.data().get("text")))
            .toList();

        assertEquals(List.of("第一条", "第二条"), userMessages,
            "两条消息都该按顺序成为一轮的输入: " + userMessages);
    }
}
