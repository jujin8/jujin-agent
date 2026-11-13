package com.jujin.agent.analysis;

import com.jujin.freeway.http.HealthResult;
import com.jujin.freeway.ioc.symbol.SymbolSource;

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

    @Override public HealthResult check() {
        boolean ready = false;
        try {
            String v = symbols.resolve("LLM_API_KEY", null);
            ready = v != null && !v.isBlank();
        } catch (Exception e) {
            LOG.debug("health readiness resolve failed: {}", e.getMessage());
        }
        // /healthz 是存活探针：没有 LLM key 时服务仍可启动（聊天/诊断禁用，
        // 设置页照常可用），不能因此返回 503 让部署脚本判定进程没起来。
        // “LLM 是否就绪”由 /api/analysis/health 的 ready 字段表达。
        if (!ready) {
            LOG.debug("[health] LLM_API_KEY 未配置：存活正常，诊断/聊天处于禁用状态");
        }
        return HealthResult.ok();
    }
}
