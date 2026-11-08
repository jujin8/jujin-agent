package com.jujin.agent.analysis;

import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * LLM 就绪度 + 市场覆盖的健康检查（{@code /health} 聚合）。
 *
 * <p>每次探测现算，不在 bind 期快照 —— 运行时补 key 后立刻生效，不必重启。
 * {@code AgentConfigLoader} 已把 DEEPSEEK 回退烘焙进 {@code LLM_API_KEY}，
 * 这里只查正统键即可覆盖全部来源。
 */
public final class AnalysisHealthCheck implements com.jujin.freeway.http.filter.HealthCheck {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(AnalysisHealthCheck.class);

    private final SymbolSource symbols;

    public AnalysisHealthCheck(SymbolSource symbols) {
        this.symbols = symbols;
    }

    @Override public Map<String, Object> check() {
        boolean ready = false;
        try {
            String v = symbols.resolve("LLM_API_KEY", null);
            ready = v != null && !v.isBlank();
        } catch (Exception e) {
            LOG.debug("health readiness resolve failed: {}", e.getMessage());
        }
        var m = new LinkedHashMap<String, Object>();
        m.put("ready", ready);
        m.put("markets", "CN,US,HK");
        return m;
    }
}
