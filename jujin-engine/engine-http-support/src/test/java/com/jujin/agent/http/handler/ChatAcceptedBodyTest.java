package com.jujin.agent.http.handler;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 202 受理体 —— **不能因为"没排队"就 500**。
 *
 * <p>实测踩到的缺陷：`Map.of(..., "queuePosition", queued ? reason : null, ...)`
 * 在正常受理（不排队）时塞了 null，`Map.of` 拒绝 null → 抛 NPE → 每一次普通提交
 * 都回 HTTP 500。这条只有真跑服务才暴露得出来，所以抽成纯函数钉住。
 */
class ChatAcceptedBodyTest {

    @Test
    void normalAcceptanceHasNoQueuePosition() {
        var body = ChatHandlers.acceptedBody(null, "main");

        assertEquals(true, body.get("accepted"));
        assertEquals(false, body.get("queued"));
        assertEquals(false, body.get("retryable"), "已受理的输入不能自动重发");
        assertFalse(body.containsKey("queuePosition"), "没排队就不该有这个字段（更不能是 null）");
        assertEquals("/api/sessions/main/events", body.get("eventsPath"));
    }

    @Test
    void queuedAcceptanceCarriesPosition() {
        var body = ChatHandlers.acceptedBody("queued(2)", "main");

        assertEquals(true, body.get("accepted"));
        assertEquals(true, body.get("queued"));
        assertEquals(false, body.get("retryable"));
        assertEquals("queued(2)", body.get("queuePosition"));
    }

    /** 任何字段都不能是 null（Map.of 的老坑，用 LinkedHashMap 也要守住不变量）。 */
    @Test
    void noNullValuesEver() {
        for (String reason : new String[]{null, "queued(1)"}) {
            var body = ChatHandlers.acceptedBody(reason, "main");
            body.forEach((k, v) -> assertNotNull(v, "字段 " + k + " 不能是 null"));
        }
    }

    @Test
    void internalEventsPathStaysInternal() {
        var body = ChatHandlers.acceptedBody(null, "main", "/internal/v1/sessions/");
        assertEquals("/internal/v1/sessions/main/events", body.get("eventsPath"));
    }

    @Test
    void sendSessionIdDefaultsToMainAndRejectsUnsafeIds() {
        assertEquals("main", ChatHandlers.sessionId(java.util.Map.of()));
        assertEquals("s-2026-11-16-abcd", ChatHandlers.sessionId(
            java.util.Map.of("sessionId", "s-2026-11-16-abcd")));
        assertThrows(RuntimeException.class, () ->
            ChatHandlers.sessionId(java.util.Map.of("sessionId", "../escape")));
    }

}
