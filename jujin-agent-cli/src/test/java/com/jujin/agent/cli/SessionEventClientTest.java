package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 帧解析 —— 客户端唯一有逻辑的地方（其余是 socket 读写）。
 *
 * <p>这里错了不会报错，只会让 TUI 显示错的东西或漏掉步骤，所以逐条钉住。
 */
class SessionEventClientTest {

    @Test
    void parsesFullEnvelope() {
        var f = SessionEventClient.parseFrame("""
            {"v":1,"seq":7,"type":"tool_started","at":1700000000123,
             "data":{"turn":2,"tool":"get_quote","toolCallId":"c1"}}
            """);

        assertNotNull(f);
        assertEquals(1, f.version());
        assertEquals(7, f.seq());
        assertEquals("tool_started", f.type());
        assertEquals(1_700_000_000_123L, f.at());
        assertEquals("get_quote", f.data().get("tool"));
    }

    /** seq 是续传的唯一依据 —— 缺了要能容忍（缺省 0），但不能崩。 */
    @Test
    void toleratesMissingFields() {
        var f = SessionEventClient.parseFrame("{\"type\":\"finished\"}");
        assertNotNull(f);
        assertEquals(0, f.seq());
        assertEquals(1, f.version(), "缺 v 时按当前版本");
        assertEquals("finished", f.type());
        assertTrue(f.data().isEmpty());
    }

    @Test
    void missingTypeBecomesUnknownNotCrash() {
        var f = SessionEventClient.parseFrame("{\"seq\":1}");
        assertNotNull(f);
        assertEquals("unknown", f.type());
    }

    /** 坏帧返回 null（上层跳过），不抛 —— 一帧坏了不该断整条流。 */
    @Test
    void badFrameReturnsNull() {
        assertNull(SessionEventClient.parseFrame("{ 这不是 JSON"));
        assertNull(SessionEventClient.parseFrame(""));
        assertNull(SessionEventClient.parseFrame(null));
    }

    @Test
    void recognisesResyncSignal() {
        var f = SessionEventClient.parseFrame("""
            {"v":1,"seq":42,"type":"resync","at":1,
             "data":{"reason":"lag","resumeAfter":42}}
            """);
        assertNotNull(f);
        assertTrue(f.isResync(), "客户端据此重连而不是继续等");
        assertEquals(42, ((Number) f.data().get("resumeAfter")).intValue());
    }

    @Test
    void normalEventIsNotResync() {
        assertFalse(SessionEventClient.parseFrame("{\"seq\":1,\"type\":\"turn_started\"}").isResync());
    }

    /** data 必须是 Map（不是 JsonObject）—— 与 SessionStore 同一个坑。 */
    @Test
    void dataIsPlainMap() {
        var f = SessionEventClient.parseFrame("""
            {"v":1,"seq":1,"type":"finished","at":1,
             "data":{"reason":"MODEL_DONE","turns":3}}
            """);
        assertNotNull(f);
        assertInstanceOf(Map.class, f.data());
        assertEquals("MODEL_DONE", f.data().get("reason"));
    }

    @Test
    void optionsFromStartHasSaneDefaults() {
        var o = SessionEventClient.Options.fromStart();
        assertEquals(0, o.after());
        assertTrue(o.maxReconnects() >= 1);
        assertFalse(o.stop().getAsBoolean());
    }
}
