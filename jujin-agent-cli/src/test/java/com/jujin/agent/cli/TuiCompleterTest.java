package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 命令补全只补稳定词，Tab 不能触发网络请求。 */
class TuiCompleterTest {

    @Test
    void completesCommandsAtLineStart() {
        assertTrue(TuiCompleter.suggestions("/he").contains("/help"));
        assertTrue(TuiCompleter.suggestions("/").contains("/status"));
        assertTrue(TuiCompleter.suggestions("hello").isEmpty());
    }

    @Test
    void completesKnownSubcommands() {
        assertTrue(TuiCompleter.suggestions("/diag ").contains("full"));
        assertTrue(TuiCompleter.suggestions("/diag f").contains("full"));
        assertTrue(TuiCompleter.suggestions("/sched ").contains("pause"));
        assertTrue(TuiCompleter.suggestions("/approvals ").contains("approve-all"));
        assertTrue(TuiCompleter.suggestions("/diag full").isEmpty(),
            "已有完整参数时不再猜下一个参数");
    }
}
