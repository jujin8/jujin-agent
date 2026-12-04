package com.jujin.agent.runtime.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ModelStopReasonTest {

    @Test
    void mapsFinishReasonAndToolCallsConsistently() {
        assertEquals(ModelStopReason.END_TURN, ModelStopReason.from("stop", false));
        assertEquals(ModelStopReason.TOOL_USE, ModelStopReason.from("stop", true),
            "非标准的 stop+tool_calls 应归一为工具调用");
        assertEquals(ModelStopReason.MAX_TOKENS, ModelStopReason.from("length", false));
        assertEquals(ModelStopReason.MAX_TOKENS, ModelStopReason.from("length", true),
            "截断优先，不被 tool_calls 掩盖");
        assertEquals(ModelStopReason.TOOL_USE, ModelStopReason.from("tool_calls", true));
        assertEquals(ModelStopReason.TOOL_USE, ModelStopReason.from(null, true));
        assertEquals(ModelStopReason.UNKNOWN, ModelStopReason.from(null, false));
        assertEquals(ModelStopReason.REFUSAL, ModelStopReason.from("refusal", false));
    }
}
