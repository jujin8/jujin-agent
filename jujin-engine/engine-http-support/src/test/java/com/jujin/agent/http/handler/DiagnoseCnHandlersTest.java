package com.jujin.agent.http.handler;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DiagnoseCnHandlersTest {

    @Test
    void completeCacheRequiresReportsPlansDecisionAndReasoning() {
        assertFalse(DiagnoseCnHandlers.isCompleteCache(Map.of()));
        assertFalse(DiagnoseCnHandlers.isCompleteCache(Map.of(
            "analystReports", "[]", "investmentPlan", "p", "tradingPlan", "t",
            "decision", "BUY", "reasoning", "r")));
        assertFalse(DiagnoseCnHandlers.isCompleteCache(Map.of(
            "analystReports", "[{}]", "investmentPlan", "p", "tradingPlan", "t",
            "decision", "", "reasoning", "r")));
        assertTrue(DiagnoseCnHandlers.isCompleteCache(Map.of(
            "analystReports", "[{}]", "investmentPlan", "p", "tradingPlan", "t",
            "decision", "BUY", "reasoning", "r")));
    }

    @Test
    void cacheResultEventFillsDefaultsAndKeepsCachedValues() {
        var event = DiagnoseCnHandlers.cacheResultEvent(Map.of(
            "code", "600519", "name", "茅台", "decision", "BUY", "confidence", 0.8));
        assertEquals("pm", event.get("node"));
        assertEquals(100, event.get("progress"));
        @SuppressWarnings("unchecked")
        var extra = (Map<String, Object>) event.get("extra");
        assertEquals("600519", extra.get("ticker"));
        assertEquals("BUY", extra.get("decision"));
        assertEquals(0.8, extra.get("confidence"));
        assertEquals("[]", extra.get("analystReportsJson"));
        assertEquals(0.8, extra.get("calibratedConfidence"));
        assertEquals("", extra.get("reasoning"));
    }
}
