package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 流式期间敲进来的东西分两类：命令和消息。
 *
 * <p>实测踩到的缺陷：`/stop` 在流式期间被当成普通文本提交给模型 —— 队列里多了一条
 * "/stop"，模型收到一句斜杠命令，而用户以为自己停了。
 */
class TuiBusyInputTest {

    @Test
    void slashInputIsACommand() {
        assertEquals(TuiMain.BusyInput.COMMAND, TuiMain.busyInputKind("/stop"));
        assertEquals(TuiMain.BusyInput.COMMAND, TuiMain.busyInputKind("  /continue "));
    }

    @Test
    void normalTextIsAMessage() {
        assertEquals(TuiMain.BusyInput.MESSAGE, TuiMain.busyInputKind("请回复数字 9"));
    }

    @Test
    void blankIsIgnored() {
        assertEquals(TuiMain.BusyInput.EMPTY, TuiMain.busyInputKind("   "));
        assertEquals(TuiMain.BusyInput.EMPTY, TuiMain.busyInputKind(null));
    }
}
