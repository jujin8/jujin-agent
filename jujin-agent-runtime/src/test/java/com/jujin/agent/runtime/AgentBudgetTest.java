package com.jujin.agent.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.core.AgentBudget;
import com.jujin.agent.runtime.loop.AgentLoop;

/** 预算数字只有一处定义，且 AgentLoop 的默认值必须与预设一致。 */
class AgentBudgetTest {

    @Test
    void loopDefaultsComeFromChatPreset() {
        assertEquals(AgentBudget.CHAT.maxTurns(), AgentLoop.DEFAULT_MAX_TURNS);
        assertEquals(AgentBudget.CHAT.maxToolCallsPerTurn(), AgentLoop.DEFAULT_MAX_TOOL_CALLS_PER_TURN);
    }

    @Test
    void presetsKeepTheirSemantics() {
        assertTrue(AgentBudget.CHAT.maxTurns() > AgentBudget.MANAGER.maxTurns(),
            "交互式可以多轮；manager 内循环对齐旧的 3 轮工具 + 1 次收尾");
        assertTrue(AgentBudget.CHAT.maxToolCallsPerTurn() > 0);
        assertTrue(AgentBudget.MANAGER.maxToolCallsPerTurn() > 0);
    }
}
