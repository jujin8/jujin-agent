package com.jujin.agent.http;

import com.jujin.agent.local.http.HttpModule;
import com.jujin.agent.runtime.config.HostProfile;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 门控路径分类表 — 双向钉住：常驻端点不得被 {@code {code}} 模板吞掉
 * （历史回归：POST /api/backtest/run 与 GET /api/dag 无 LLM key 时 503），
 * LLM 端点不得漏网。
 */
class LocalLlmGateTest {

    /**
     * 门控清单现在**从注册表派生**（{@code HttpModule.addLlm} 打标 + 启动钩子安装），
     * 单测里手工装一份等价清单：两条模板 + 两条静态路径（其中 history 会被
     * {@code /api/analysis/{code}} 吞掉，正是旧实现那 8 条例外要处理的情况）。
     */
    @org.junit.jupiter.api.BeforeAll
    static void installFromRealModule() {
        var module = new HttpModule();
        java.util.List<com.jujin.freeway.http.route.Route> routes;
        try (var c = com.jujin.freeway.ioc.Freeway.create(binder -> {
            binder.bind(HostProfile.class).to(x -> HostProfile.local());
            binder.bind(com.jujin.agent.llm.LlmCredentialSource.class)
                .to(x -> account -> null);
            module.bind(binder);
        })) {
            routes = c.extension(com.jujin.freeway.http.route.Route.class).all();
        }
        LlmGate.install(module.llmRoutePaths(),
            routes.stream().map(com.jujin.freeway.http.route.Route::path).toList());
    }

    @Test
    void permanentEndpointsAreNeverGated() {
        for (var path : new String[]{
            "/api/backtest/run", "/api/backtest/progress", "/api/backtest/results",
            "/api/backtest/latest", "/api/diagnosis-replay/runs/r-abc",
            "/api/analysis/history", "/api/analysis/stats",
            "/api/analysis/latest", "/api/analysis/batch/status", "/api/dag",
            "/api/setup/status", "/api/setup/llm/test"}) {
            assertFalse(LlmGate.isLlmPath(path), "常驻端点被误门控: " + path);
        }
    }

    @Test
    void helpCarriesStableCodeAndLocalSetupUrl() {
        assertEquals("LLM_NOT_CONFIGURED", LlmGate.help(true).get("code"));
        assertEquals("/setup", LlmGate.help(true).get("setupUrl"));
    }

    @Test
    void llmEndpointsAreGated() {
        assertTrue(LlmGate.isLlmPath("/api/analysis/600519"));
        assertTrue(LlmGate.isLlmPath("/api/analysis/600519/stream"));
        assertTrue(LlmGate.isLlmPath("/api/diagnosis-replay/600519"));
        assertTrue(LlmGate.isLlmPath("/api/diagnosis-replay/batch/CN"));
        assertTrue(LlmGate.isLlmPath("/api/chat"));
        // 尾斜杠不穿透
        assertTrue(LlmGate.isLlmPath("/api/analysis/600519/"));
        assertFalse(LlmGate.isLlmPath("/api/analysis/history/"));
    }
}
