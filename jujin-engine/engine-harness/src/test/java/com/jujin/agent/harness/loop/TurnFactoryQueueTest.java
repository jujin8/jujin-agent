package com.jujin.agent.harness.loop;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.loop.TurnExecution;
import com.jujin.agent.effects.ApprovalGrants;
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

    private static SessionKey key(String sid) { return SessionKey.of(ACC, sid); }

    private static TurnFactory factory(SessionStore store, TurnQueue queue) {
        var turns = new TurnRunner(store, new SessionHub(store));
        var async = new AsyncTurns(turns);
        // 空能力池 → 每轮都会失败，但"失败"不影响队列语义的验证；
        // 这里只需要它真的跑完一轮（RUNNING → IDLE）
        var agentTurn = new TurnExecution(new AbilityCatalog(List.of()), null);
        return new TurnFactory(turns, async, agentTurn, new ApprovalGrants(), store, queue, 600_000);
    }

    /** 等后台把当前轮和队列都跑完，避免 TempDir 清理与后台线程打架。 */
    private static void awaitSettled(SessionStore store, TurnQueue queue, String sessionId) {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (queue.size(key(sessionId)) == 0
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
        var store = new SessionStore(new InMemorySessionRepository());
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

    /**
     * Stop 之后队列**暂停**：不自动续跑，但也不清空。
     * 再发新消息同样只入队 —— 不许新输入静默撤销用户按下的停止。
     */
    private static java.util.List<String> userMessages(SessionStore store, String sessionId) {
        return store.events(ACC, sessionId).stream()
            .filter(e -> "message".equals(e.type()))
            .filter(e -> "user".equals(String.valueOf(e.data().get("role"))))
            .map(e -> String.valueOf(e.data().get("text")))
            .toList();
    }

    /** 只等当前这一轮收尾（暂停时队列不会清空，不能等"settled"）。 */
    private static void awaitIdle(SessionStore store, String sessionId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline
            && store.storedTurnState(ACC, sessionId) != SessionStore.TurnState.IDLE) {
            Thread.sleep(20);
        }
    }

    @Test
    void stopPausesQueueAndNewInputDoesNotResumeIt(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var queue = new TurnQueue();
        var f = factory(store, queue);

        f.submitInteractive(AccountContext.local(), "s4", "第一条", false);
        f.submitInteractive(AccountContext.local(), "s4", "第二条", false);

        assertTrue(f.interrupt(ACC, "s4"), "停止应反映当时有任务在跑");
        assertTrue(f.isQueuePaused(ACC, "s4"), "停止必须暂停队列");

        // 停止后再生效的那条：只能进队列，不能把暂停悄悄解除
        f.submitInteractive(AccountContext.local(), "s4", "第三条", false);
        assertTrue(f.isQueuePaused(ACC, "s4"), "新消息不得静默解除暂停");

        // 等第一条真的跑起来并收尾（异步提交，需要给它一点时间）
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && userMessages(store, "s4").isEmpty()) {
            Thread.sleep(20);
        }
        awaitIdle(store, "s4");
        assertTrue(queue.size(key("s4")) >= 1, "暂停不清空队列 —— 没跑的那几条还在");
        assertEquals(1, userMessages(store, "s4").size(),
            "暂停期间不该有新的轮次被执行: " + userMessages(store, "s4"));
    }

    /** 显式"继续发送"才会解除暂停，并把队列跑起来。 */
    @Test
    void resumeRunsThePausedQueue(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var queue = new TurnQueue();
        var f = factory(store, queue);

        f.submitInteractive(AccountContext.local(), "s5", "第一条", false);
        f.submitInteractive(AccountContext.local(), "s5", "第二条", false);
        f.interrupt(ACC, "s5");
        long wait = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < wait && userMessages(store, "s5").isEmpty()) {
            Thread.sleep(20);
        }
        awaitIdle(store, "s5");
        assertTrue(f.isQueuePaused(ACC, "s5"));

        int queued = f.resumeQueue(AccountContext.local(), "s5", false);
        assertTrue(queued >= 0, "恢复应返回排队条数");

        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline
            && (queue.size(key("s5")) > 0
                || store.storedTurnState(ACC, "s5") != SessionStore.TurnState.IDLE)) {
            Thread.sleep(20);
        }
        assertFalse(f.isQueuePaused(ACC, "s5"), "继续发送后不该还是暂停态");
        assertEquals(0, queue.size(key("s5")), "继续发送后队列应被跑空");
    }

    /**
     * 同步/单请求流占着会话租约时，异步提交必须排队而不是“受理后静默丢失”。
     *
     * <p>AsyncTurns 的 running 登记只覆盖异步入口；BFF 的 chat/stream 和同步
     * `/api/chat` 只持有 TurnRunner 租约。旧逻辑会受理异步请求，随后 `turns.run`
     * 拿到 BUSY 直接返回，既没写 user 消息也没进队列。
     */
    @Test
    void submitWhileSyncTurnHoldsLeaseIsQueued(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = new TurnRunner(store, new SessionHub(store));
        var async = new AsyncTurns(turns);
        var base = new TurnExecution(new AbilityCatalog(List.of()), null);
        var queue = new TurnQueue();
        var f = new TurnFactory(turns, async, base, new ApprovalGrants(), store, queue, 600_000);

        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sync = Thread.ofVirtual().start(() -> turns.run(ACC, "s-sync",
            ctx -> {
                started.countDown();
                try { release.await(); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return Boolean.TRUE;
            }, null, null));

        assertTrue(started.await(2, TimeUnit.SECONDS), "同步轮应已抢到租约");
        var accepted = f.submitInteractive(AccountContext.local(), "s-sync", "异步消息", false);

        assertTrue(accepted.accepted(), "忙时应受理为排队");
        assertTrue(accepted.reason() != null && accepted.reason().startsWith("queued("),
            "应明确是排队: " + accepted.reason());
        assertEquals(1, queue.size(key("s-sync")), "消息应进入队列");
        assertTrue(userMessages(store, "s-sync").isEmpty(),
            "排队消息不能在真正执行前写 user 事件");

        release.countDown();
        sync.join(2000);
    }

    /**
     * 待审批期间队列必须停住：上一轮还在等用户点头，不能把下一条当成新一轮跑。
     */
    @Test
    void queuedTurnDoesNotRunWhileApprovalIsPending(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        var turns = new TurnRunner(store, hub);
        var async = new AsyncTurns(turns);
        var queue = new TurnQueue();
        var pending = new com.jujin.agent.harness.approval.PendingApprovals(store, hub);
        var mailbox = new SteerMailbox();
        var steers = new TurnSteerInbox(turns, queue, mailbox, pending,
            (account, sessionId, text, hitl) -> AsyncTurns.Accepted.ok());
        var bodyCalled = new java.util.concurrent.atomic.AtomicBoolean();
        var drain = new TurnQueueDrain(turns, async, queue, steers, pending,
            (account, message, hitl, ctx) -> {
                bodyCalled.set(true);
                return new TurnExecution.Result(null, false, "ABORTED", 1, 0, 0,
                    List.of(), List.of(), null, null);
            });

        new com.jujin.agent.session.SessionRecorder(store, ACC, "s-hitl", null).progress(
            "approval_requested", java.util.Map.of(
                "approvalId", "a1",
                "calls", List.of(java.util.Map.of(
                    "callId", "c1", "tool", "save_report", "decision", "ASK"))));
        queue.offer(new TurnQueue.Item(ACC, "s-hitl", "审批期间排队的消息", true));

        drain.drain(AccountContext.local(), "s-hitl", true);

        assertFalse(bodyCalled.get(), "HITL 待审批时不能执排队消息");
        assertEquals(1, queue.size(key("s-hitl")), "消息应留在队列里等审批恢复");
    }

    /** 跑完一轮后，排队的消息会被**同一个线程**接着跑掉。 */
    @Test
    void queuedTurnRunsAfterCurrentOneFinishes(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var queue = new TurnQueue();
        var f = factory(store, queue);

        f.submitInteractive(AccountContext.local(), "s3", "第一条", false);
        f.submitInteractive(AccountContext.local(), "s3", "第二条", false);

        // 首轮结束到第二轮真正落 message 事件之间存在窗口；不能只看
        // queue=0 + IDLE 就断言，否则偶发只看到第一条。
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && userMessages(store, "s3").size() < 2) {
            Thread.sleep(20);
        }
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
