package com.jujin.agent.http;

import com.jujin.agent.http.support.ApiException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LlmGateTest {

    @Test
    void installedRoutesDistinguishLlmTemplatesFromStaticPaths() {
        LlmGate.install(
            List.of("/api/analysis/{code}", "/api/chat"),
            List.of("/api/analysis/{code}", "/api/chat", "/api/analysis/history", "/healthz"));

        assertTrue(LlmGate.isLlmPath("/api/analysis/600519"));
        assertTrue(LlmGate.isLlmPath("/api/chat/"));
        assertFalse(LlmGate.isLlmPath("/api/analysis/history"));
        assertFalse(LlmGate.isLlmPath("/healthz"));
        assertFalse(LlmGate.isLlmPath(null));
        assertEquals(List.of("/api/analysis/{code}", "/api/chat"), LlmGate.llmPathStrings());
    }

    @Test
    void helpCarriesStableCodeAndSetupPath() {
        assertEquals("LLM_NOT_CONFIGURED", LlmGate.help(true).get("code"));
        assertTrue(LlmGate.help(true).containsKey("help"));
    }

    @Test
    void analysisBatchRejectsAboveLimitWith400() {
        assertDoesNotThrow(() -> AnalysisLimits.requireDiagnosisBatch(5, "批量诊断"));
        var error = assertThrows(ApiException.class,
            () -> AnalysisLimits.requireDiagnosisBatch(6, "批量诊断"));
        assertEquals(400, error.status());
        assertTrue(error.getMessage().contains("最多 5 只"));
    }
}
