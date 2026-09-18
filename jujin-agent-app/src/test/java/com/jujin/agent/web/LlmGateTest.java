package com.jujin.agent.web;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 门控路径分类表 — 双向钉住：常驻端点不得被 {@code {code}} 模板吞掉
 * （历史回归：POST /api/backtest/run 与 GET /api/dag 无 LLM key 时 503），
 * LLM 端点不得漏网。
 */
class LlmGateTest {

    @Test
    void permanentEndpointsAreNeverGated() {
        for (var path : new String[]{
            "/api/backtest/run", "/api/backtest/progress", "/api/backtest/results",
            "/api/backtest/latest", "/api/analysis/history", "/api/analysis/stats",
            "/api/analysis/latest", "/api/analysis/batch/status", "/api/dag"}) {
            assertFalse(LlmGate.isLlmPath(path), "常驻端点被误门控: " + path);
        }
    }

    @Test
    void llmEndpointsAreGated() {
        assertTrue(LlmGate.isLlmPath("/api/analysis/600519"));
        assertTrue(LlmGate.isLlmPath("/api/analysis/600519/stream"));
        assertTrue(LlmGate.isLlmPath("/api/backtest/600519"));
        assertTrue(LlmGate.isLlmPath("/api/backtest/batch/CN"));
        assertTrue(LlmGate.isLlmPath("/api/chat"));
        // 尾斜杠不穿透
        assertTrue(LlmGate.isLlmPath("/api/analysis/600519/"));
        assertFalse(LlmGate.isLlmPath("/api/analysis/history/"));
    }
}
