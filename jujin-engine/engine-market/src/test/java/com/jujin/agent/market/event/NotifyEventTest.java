package com.jujin.agent.market.event;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/** 账户内事件必须携带 accountId；SSE JSON 不得把 accountId 暴露给客户端。 */
class NotifyEventTest {

    @Test
    void accountScopedEventsCarryAccountId() {
        assertEquals("acct-a", new NotifyEvent.DiagnosisStarted("acct-a", "600519", "CN")
            .accountId());
        assertEquals("acct-a", new NotifyEvent.DiagnosisDone("acct-a", "600519", "CN",
            "BUY", 80, 20).accountId());
        assertEquals("acct-b", new NotifyEvent.DiagnosisFailed("acct-b", "600519", "boom")
            .accountId());
        assertEquals("acct-c", new NotifyEvent.PriceAlert("acct-c", "600519", "茅台",
            "above", new BigDecimal("1800"), "hit").accountId());
    }

    @Test
    void globalEventsKeepNullScope() {
        assertNull(new NotifyEvent.DataCollectStarted(3).accountId());
        assertNull(new NotifyEvent.DataCollectDone(10, 3).accountId());
    }

    @Test
    void ssePayloadDoesNotLeakAccountId() {
        var events = new NotifyEvent[]{
            new NotifyEvent.DiagnosisStarted("acct-secret", "600519", "CN"),
            new NotifyEvent.DiagnosisDone("acct-secret", "600519", "CN", "BUY", 80, 20),
            new NotifyEvent.DiagnosisFailed("acct-secret", "600519", "boom"),
            new NotifyEvent.PriceAlert("acct-secret", "600519", "茅台", "above",
                new BigDecimal("1800"), "hit"),
            new NotifyEvent.WatchReview("acct-secret", "s1", "e1", "summary", "t1", true)
        };
        for (var event : events) {
            String sse = event.toSse();
            assertFalse(sse.contains("acct-secret"), "SSE 不应输出 accountId: " + sse);
            assertFalse(sse.contains("accountId"), "SSE 不应输出 accountId 字段: " + sse);
            assertTrue(sse.contains("\"type\""), sse);
        }
    }
}
