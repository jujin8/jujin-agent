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
 * 插话的**归宿判定**与**收尾转队列** —— 这一层决定用户看到什么。
 *
 * <p>三种归宿：空闲 → 当成新一轮；运行中 → 进邮箱；邮箱满 → 转排队。
 * 无论哪种，"用户说了话"都必须留下记录；一条都不能静默消失。
 */
class TurnFactorySteerTest {

    private static final String ACC = AccountContext.LOCAL_ID;
    private static final String SID = "s-steer";

    private static TurnFactory factory(SessionStore store, TurnQueue queue) {
        var turns = new TurnRunner(store, new SessionHub(store));
        var async = new AsyncTurns(turns);
        return new TurnFactory(turns, async, new TurnExecution(new AbilityCatalog(List.of()), null),
            new ApprovalGrants(), store, queue, 600_000);
    }

    private static boolean hasUserMessage(SessionStore store, String text) {
        return store.events(ACC, SID).stream().anyMatch(e -> "message".equals(e.type())
            && "user".equals(e.data().get("role")) && text.equals(e.data().get("text")));
    }

    /** 空闲时插话就是普通一轮 —— 用户要的是这句话被执行，不是一个"你没赶上"。 */
    @Test
    void idleSessionTurnsSteerIntoANormalTurn(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var f = factory(store, new TurnQueue());

        var receipt = f.steer(AccountContext.local(), SID, "补一句", false);

        assertTrue(receipt.ok());
        assertEquals(TurnFactory.Mode.STARTED, receipt.mode());
        // 作为一轮跑过：事件流里有这条 user 消息。
        // 异步路径在**轮到它时**才写（这正是排队消息的既有约定），所以要等一小会。
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline && !hasUserMessage(store, "补一句")) {
            Thread.sleep(20);
        }
        assertTrue(hasUserMessage(store, "补一句"), "空闲时插话就是一轮，user 消息必须落盘");
    }

    /** 超长直接拒绝（插进半句话比拒绝更糟）。 */
    @Test
    void tooLongIsRejected(@TempDir Path dir) {
        var f = factory(new SessionStore(new InMemorySessionRepository()), new TurnQueue());
        var receipt = f.steer(AccountContext.local(), SID,
            "x".repeat(SteerMailbox.MAX_TEXT_CHARS + 1), false);
        assertEquals(TurnFactory.Mode.REJECTED, receipt.mode());
        assertEquals("TOO_LONG", receipt.reason());
    }

    @Test
    void emptyIsRejected(@TempDir Path dir) {
        var f = factory(new SessionStore(new InMemorySessionRepository()), new TurnQueue());
        assertEquals(TurnFactory.Mode.REJECTED,
            f.steer(AccountContext.local(), SID, "  ", false).mode());
    }

    /**
     * 收尾转队列：邮箱里没被消费的补充不能在轮结束时消失。
     *
     * <p>这是这个功能最坏的失败形态 —— 服务端回过"已补充"，结果什么都没发生。
     */
    @Test
    void leftoversAreQueuedWhenTheTurnEnds(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var queue = new TurnQueue();
        var f = factory(store, queue);

        // 直接投进邮箱再收尾（这里验的是"收尾这一下"，不必真跑一轮）
        assertNotNull(f.mailboxForTest().offer(SessionKey.of(ACC, SID), "没赶上的一句话"));

        f.settleSteersForTest(AccountContext.local(), SID, true);

        assertEquals(1, queue.size(SessionKey.of(ACC, SID)), "应转进队列而不是丢掉");
        assertEquals("没赶上的一句话", queue.peekAll(SessionKey.of(ACC, SID)).get(0).message());
        assertTrue(queue.peekAll(SessionKey.of(ACC, SID)).get(0).alreadyWritten(),
            "投递时已经写过 user 事件，转队列后不能再写第二条");
        assertTrue(store.events(ACC, SID).stream().anyMatch(e ->
            com.jujin.agent.runtime.event.SessionEventType.STEER_QUEUED.type().equals(e.type())
                && "RUN_INTERRUPTED".equals(e.data().get("reason"))));
    }

    /**
     * 残余补充转排队时沿用原 steer 的 hitl 标志（e3）：
     * 非交互轮次（hitl=false）的插话不能被硬编码成需要审批。
     */
    @Test
    void leftoversKeepOriginalHitlFlag(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var queue = new TurnQueue();
        var turns = new TurnRunner(store, new SessionHub(store));
        var async = new AsyncTurns(turns);
        var f = new TurnFactory(turns, async, new TurnExecution(new AbilityCatalog(List.of()), null),
            new ApprovalGrants(), store, queue, 600_000);

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var thread = Thread.ofVirtual().start(() -> {
            try {
                turns.run(ACC, SID, ctx -> {
                    entered.countDown();
                    release.await();
                    return "done";
                }, null);
            } catch (Exception ignored) {
                // 测试只关心 steer 标志
            }
        });
        assertTrue(entered.await(2, TimeUnit.SECONDS), "测试轮应已进入执行");
        try {
            var receipt = f.steer(AccountContext.local(), SID, "非交互补充", false);
            assertEquals(TurnFactory.Mode.STEERED, receipt.mode());
            f.settleSteersForTest(AccountContext.local(), SID, false);
        } finally {
            release.countDown();
            thread.join(3000);
        }
        var item = queue.peekAll(SessionKey.of(ACC, SID)).get(0);
        assertEquals("非交互补充", item.message());
        assertFalse(item.hitl(), "转排队必须沿用原 hitl=false，不能硬编码 true");
    }

    /** 队列也满：必须显式报"没送达"，不许静默。 */
    @Test
    void queueFullReportsDropped(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var queue = new TurnQueue();
        var f = factory(store, queue);
        for (int i = 0; i < TurnQueue.MAX_PER_SESSION; i++) {
            queue.offer(new TurnQueue.Item(ACC, SID, "占位" + i, false));
        }
        f.mailboxForTest().offer(SessionKey.of(ACC, SID), "没地方放的补充");

        f.settleSteersForTest(AccountContext.local(), SID, false);

        assertTrue(store.events(ACC, SID).stream().anyMatch(e ->
            com.jujin.agent.runtime.event.SessionEventType.STEER_DROPPED.type().equals(e.type())),
            "转排队失败必须留事件，否则用户以为等着就行");
    }

    /**
     * 转队列的条目**不会**再写一遍 user 消息。
     *
     * <p>真机跑出来的缺陷：插话转队列后，轮次执行时又写了一条 message，
     * 时间线上同一句话出现两次（事件里一眼能看到 seq 643 与 793 内容相同）。
     */
    @Test
    void queuedSteerDoesNotWriteTheUserMessageTwice(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var queue = new TurnQueue();
        var f = factory(store, queue);

        f.mailboxForTest().offer(SessionKey.of(ACC, SID), "不该写两遍的话");
        f.settleSteersForTest(AccountContext.local(), SID, false);
        assertEquals(1, queue.size(SessionKey.of(ACC, SID)));

        // 直接驱动 drain：这一步以前会无条件写 user 消息
        f.drainForTest(AccountContext.local(), SID);

        long userMessages = store.events(ACC, SID).stream()
            .filter(e -> "message".equals(e.type()))
            .filter(e -> "user".equals(e.data().get("role")))
            .filter(e -> "不该写两遍的话".equals(e.data().get("text")))
            .count();
        assertEquals(0, userMessages,
            "投递时那条已写（这里直接收尾没写），执行时不该再写 —— 实际: " + userMessages);
    }
    /** 回执的 ok 必须按“已受理”判断，UNKNOWN 不能伪装成成功。 */
    @Test
    void retryPolicySeparatesAcceptedFromUnknown() {
        assertTrue(new TurnFactory.SteerReceipt(TurnFactory.Mode.STEERED, "st", 0, null).ok());
        assertFalse(new TurnFactory.SteerReceipt(TurnFactory.Mode.UNKNOWN, null, 0, "ACK_LOST").ok());
        assertFalse(new TurnFactory.SteerReceipt(TurnFactory.Mode.UNKNOWN, null, 0, "ACK_LOST").retryable(),
            "ACK 丢失不能自动重发");
        assertFalse(new TurnFactory.SteerReceipt(TurnFactory.Mode.QUEUED, null, 2, "BOX_FULL").retryable());
        assertTrue(new TurnFactory.SteerReceipt(TurnFactory.Mode.REJECTED, null, 0, "QUEUE_FULL").retryable());
        assertEquals(3, TurnFactory.queuedPosition("queued(3)"));
        assertEquals(0, TurnFactory.queuedPosition("queued(bad)"));
    }


}
