package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.session.SessionKey;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 有界输入的队列语义。
 *
 * <p>没有队列时，用户连发第二条会被 409/429 丢掉 —— 而"等一下，还有个条件"是最常见的说法。
 * 但队列必须有界：无界在"按住发送"时会吃光内存，而且积压几百条本来也没有意义。
 */
class TurnQueueTest {

    private static SessionKey key(String sid) { return SessionKey.of("local", sid); }

    private static TurnQueue.Item item(String sid, String msg) {
        return new TurnQueue.Item("local", sid, msg, false);
    }

    @Test
    void fifoOrderIsPreserved() {
        var q = new TurnQueue();
        assertEquals(1, q.offer(item("s1", "A")));
        assertEquals(2, q.offer(item("s1", "B")));

        assertEquals("A", q.poll(key("s1")).message());
        assertEquals("B", q.poll(key("s1")).message());
        assertNull(q.poll(key("s1")));
    }

    @Test
    void queueIsBoundedAndReportsFull() {
        var q = new TurnQueue();
        for (int i = 0; i < TurnQueue.MAX_PER_SESSION; i++) {
            assertTrue(q.offer(item("s1", "m" + i)) > 0, "第 " + (i + 1) + " 条应能入队");
        }
        assertEquals(-1, q.offer(item("s1", "溢出")), "超过上限必须明确拒绝");
        assertEquals(TurnQueue.MAX_PER_SESSION, q.size(key("s1")));
    }

    /** 抢闸失败时放回队首：顺序不能乱（否则排队的消息会被后发的插队）。 */
    @Test
    void offerFrontKeepsOrder() {
        var q = new TurnQueue();
        q.offer(item("s1", "B"));
        q.offerFront(item("s1", "A"));

        assertEquals("A", q.poll(key("s1")).message());
        assertEquals("B", q.poll(key("s1")).message());
    }

    /** 暂停期间队列不动（Stop 之后不自动续跑），恢复后照常取出。 */
    @Test
    void pausedQueueDoesNotDrain() {
        var q = new TurnQueue();
        q.offer(item("s1", "A"));
        q.pause(key("s1"));

        assertTrue(q.isPaused(key("s1")));
        assertNull(q.poll(key("s1")), "暂停期间不该取到队头");
        assertEquals(1, q.size(key("s1")), "暂停不清空队列 —— 消息还在");

        q.resume(key("s1"));
        assertEquals("A", q.poll(key("s1")).message());
    }

    /** 暂停/恢复都可重复调用（同一动作可能被重复触发）。 */
    @Test
    void pauseAndResumeAreIdempotent() {
        var q = new TurnQueue();
        q.pause(key("s1"));
        q.pause(key("s1"));
        assertTrue(q.isPaused(key("s1")));
        q.resume(key("s1"));
        q.resume(key("s1"));
        assertFalse(q.isPaused(key("s1")));
    }

    /** 会话之间互不干扰。 */
    @Test
    void queuesArePerSession() {
        var q = new TurnQueue();
        q.offer(item("s1", "A"));
        q.offer(item("s2", "B"));

        assertEquals(1, q.size(key("s1")));
        assertEquals("B", q.poll(key("s2")).message());
        assertEquals(1, q.size(key("s1")), "取 s2 不该动 s1");
    }
}
