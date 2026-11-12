package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.core.SteerNote;
import com.jujin.agent.runtime.session.SessionKey;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 邮箱语义：有界、FIFO、按会话隔离、满了返回 null（调用方转排队，不是丢）。
 */
class SteerMailboxTest {

    private static SessionKey key(String sid) { return SessionKey.of("local", sid); }

    @Test
    void drainKeepsArrivalOrder() {
        var box = new SteerMailbox();
        box.offer(key("s1"), "第一句");
        box.offer(key("s1"), "第二句");

        assertEquals(List.of("第一句", "第二句"),
            box.drain(key("s1")).stream().map(SteerNote::text).toList(),
            "到达顺序就是注入顺序，不能重排");
        assertTrue(box.drain(key("s1")).isEmpty(), "取过就空了");
    }

    @Test
    void boxIsBounded() {
        var box = new SteerMailbox();
        for (int i = 0; i < SteerMailbox.MAX_PER_SESSION; i++) {
            assertNotNull(box.offer(key("s1"), "m" + i));
        }
        assertNull(box.offer(key("s1"), "溢出"), "满了要明确告诉调用方（它负责转排队）");
        assertEquals(SteerMailbox.MAX_PER_SESSION, box.size(key("s1")));
    }

    /** 超长按上限截断，而不是拒绝：插话被截断还能用，被拒绝就白说了。 */
    @Test
    void longTextIsClipped() {
        var box = new SteerMailbox();
        var note = box.offer(key("s1"), "x".repeat(SteerMailbox.MAX_TEXT_CHARS + 100));
        assertNotNull(note);
        assertEquals(SteerMailbox.MAX_TEXT_CHARS, note.text().length());
    }

    @Test
    void blankIsRejected() {
        var box = new SteerMailbox();
        assertNull(box.offer(key("s1"), "   "));
        assertNull(box.offer(key("s1"), null));
        assertEquals(0, box.size(key("s1")));
    }

    /** 会话之间互不可见（一个会话的补充不能注入到另一轮）。 */
    @Test
    void boxesArePerSession() {
        var box = new SteerMailbox();
        box.offer(key("s1"), "给 s1 的");
        box.offer(key("s2"), "给 s2 的");

        assertEquals(List.of("给 s1 的"), box.drain(key("s1")).stream().map(SteerNote::text).toList());
        assertEquals(1, box.size(key("s2")), "取 s1 不该动 s2");
    }

    /** id 唯一：客户端靠它把气泡从"发送中"改成"已送达"。 */
    @Test
    void idsAreUnique() {
        var box = new SteerMailbox();
        var ids = List.of(box.offer(key("s1"), "a"), box.offer(key("s2"), "b"), box.offer(key("s1"), "c"))
            .stream().map(SteerNote::id).toList();
        assertEquals(3, ids.stream().distinct().count());
    }
}
