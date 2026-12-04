package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TUI 对**新输入契约**的解析。
 *
 * <p>实测发现的老行为：忙时服务端返回 429，TUI 提示"稍后再试"；队列上线后服务端改成
 * **202 + queued(n)**，而 TUI 仍按"提交成功"处理并去订阅事件流 —— 那一轮根本还没开始，
 * 用户看到的是"消息发出去了，然后什么都没有"。
 *
 * <p>这里钉住两件事：能认出排队响应、取得到位置。
 */
class TuiQueueContractTest {

    @Test
    void queuedResponseIsRecognized() {
        String body = "{\"accepted\":true,\"queued\":true,\"queuePosition\":\"queued(2)\","
            + "\"sessionId\":\"s-1\",\"eventsPath\":\"/api/sessions/s-1/events\"}";

        assertEquals("2", TuiMain.queuedPosition(body),
            "要能取出排队位置，界面才好说'第几位'");
        assertEquals("s-1", TuiMain.extractSessionId(body));
    }

    /** 正常受理（没排队）时不该误判成排队。 */
    @Test
    void normalAcceptedResponseIsNotQueued() {
        String body = "{\"accepted\":true,\"queued\":false,\"queuePosition\":null,"
            + "\"sessionId\":\"s-1\"}";

        assertNull(TuiMain.queuedPosition(body));
    }

    @Test
    void nullBodyIsSafe() {
        assertNull(TuiMain.queuedPosition(null));
    }
}
