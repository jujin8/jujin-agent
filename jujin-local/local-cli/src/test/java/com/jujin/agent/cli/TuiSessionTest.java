package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 会话生命周期：初始会话、本地新会话 id、聊天提交体必须带 sessionId。 */
class TuiSessionTest {

    @Test
    void defaultSessionIsMainAndCanBeOverridden() {
        var base = "http://127.0.0.1:1";
        assertEquals("main", new TuiMain(base, "local").sessionId());
        assertEquals("chat-1", new TuiMain(base, "local", "chat-1").sessionId());
        assertEquals("main", new TuiMain(base, "local", "bad id").sessionId(),
            "非法初始 id 要回退到 main，而不是带着非法值发请求");
    }

    @Test
    void generatedSessionIdMatchesServerRulesAndIsUnique() {
        var a = TuiMain.newSessionId();
        var b = TuiMain.newSessionId();
        assertTrue(TuiMain.validSessionId(a), a);
        assertTrue(TuiMain.validSessionId(b), b);
        assertNotEquals(a, b);
        assertFalse(TuiMain.validSessionId("bad id"));
        assertFalse(TuiMain.validSessionId("x".repeat(65)));
    }

    @Test
    void chatBodyCarriesSelectedSession() {
        var body = TuiMain.chatBody("你好", "chat-1");
        assertTrue(body.contains("\"sessionId\":\"chat-1\""), body);
        assertTrue(body.contains("\"hitl\":true"), body);
        assertFalse(TuiMain.chatBody("你好", "").contains("sessionId"));
    }
}
