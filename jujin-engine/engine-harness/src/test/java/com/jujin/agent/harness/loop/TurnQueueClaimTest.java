package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.session.SessionKey;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TurnQueueClaimTest {
    private static final SessionKey KEY = SessionKey.of("local", "s1");

    private static TurnQueue queue() {
        return new TurnQueue();
    }

    private static TurnQueue.Item item(String text) {
        return new TurnQueue.Item("local", "s1", text, false);
    }

    @Test
    void failedStartPutsTheSameItemBackAtTheFront() {
        var q = queue();
        q.offer(item("一"));
        q.offer(item("二"));

        var claim = q.claim(KEY);
        assertNotNull(claim);
        assertEquals("一", claim.item().message());
        assertEquals(1, q.size(KEY));
        assertEquals(1, q.inFlight(KEY));

        assertTrue(q.settle(claim, false), "当前凭证应能回队");
        assertEquals(2, q.size(KEY));
        assertEquals(0, q.inFlight(KEY), "settle 后没有未结凭证");
        assertEquals("一", q.claim(KEY).item().message(), "失败后必须回到队首，不能丢");
    }

    @Test
    void successfulSettlementDropsTheItem() {
        var q = queue();
        q.offer(item("一"));
        q.offer(item("二"));
        var claim = q.claim(KEY);

        assertTrue(q.settle(claim, true));
        assertEquals(1, q.size(KEY));
        assertEquals("二", q.claim(KEY).item().message());
    }

    @Test
    void secondClaimDoesNotOverwriteInFlightClaim() {
        var q = queue();
        q.offer(item("一"));
        q.offer(item("二"));
        var current = q.claim(KEY);
        assertNull(q.claim(KEY), "已有未结凭证时不能覆盖，也不能取走第二条");
        assertEquals(1, q.inFlight(KEY));
        assertEquals(1, q.size(KEY), "第二条必须留在队列里");

        assertTrue(q.settle(current, false), "当前凭证仍能把第一条放回队首");
        assertEquals(2, q.size(KEY));
        assertEquals("一", q.claim(KEY).item().message());
    }

    @Test
    void restoredQueueInvalidatesOldClaim() {
        var q = queue();
        q.offer(item("一"));
        var old = q.claim(KEY);
        q.restore("local", "s1", java.util.List.of(item("二")), false);
        q.resume(KEY);   // 恢复一律先暂停，测试里显式继续

        assertFalse(q.settle(old, false), "旧凭证不能再改新队首");
        assertEquals(1, q.size(KEY), "恢复的队列不能被旧凭证回滚");
        assertEquals("二", q.claim(KEY).item().message());
    }

    @Test
    void clearInvalidatesClaims() {
        var q = queue();
        q.offer(item("一"));
        var claim = q.claim(KEY);
        q.clear(KEY);
        assertFalse(q.settle(claim, false));
        assertEquals(0, q.size(KEY));
        assertEquals(0, q.inFlight(KEY));
    }
}
