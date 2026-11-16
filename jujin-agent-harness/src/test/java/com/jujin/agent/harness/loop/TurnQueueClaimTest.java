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
    void staleClaimCannotPushItsItemBack() {
        var q = queue();
        q.offer(item("一"));
        q.offer(item("二"));
        var old = q.claim(KEY);
        var current = q.claim(KEY);             // 模拟并发/新轮次抢走
        assertFalse(q.settle(old, false), "旧凭证不能再改队首");
        assertEquals("二", current.item().message());
        assertEquals(0, q.size(KEY));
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
