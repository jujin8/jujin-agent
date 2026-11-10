package com.jujin.agent.analysis;

import com.jujin.agent.market.index.StockInfoIndex;
import com.jujin.agent.storage.db.KlineStore;
import com.jujin.agent.storage.db.PrecomputedFactorStore;
import com.jujin.agent.quant.factor.FactorEngine;
import com.jujin.agent.quant.contract.SelfCheckContext;
import com.jujin.agent.quant.contract.SelfCheckResult;
import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 策略健康基座 — 对全部注册的 {@link StrategyPlugin} 执行自检并聚合结果。
 *
 * <p>分级处置（与 {@link SelfCheckResult} 语义对应）：
 * <ul>
 *   <li>{@code ok=true, warnings 非空} — 可用，数据有缺口（回测自动补算/降级）</li>
 *   <li>{@code ok=false} — 静态错误，策略被禁用，请求回退 VALUE</li>
 * </ul>
 *
 * <p>quick 模式结果缓存 5 分钟（TTL；插件列表由容器装配期固定，无需额外失效）；
 * full 模式每次强制重跑（分钟级，供运维手动触发）。
 */
public final class StrategyHealthService {

    private static final long TTL_MS = 5 * 60_000L;

    private final List<StrategyPlugin> plugins;
    private final SelfCheckContext ctx;

    private volatile Map<String, SelfCheckResult> quickCache;
    private volatile long quickCacheAt;

    @Inject
    public StrategyHealthService(List<StrategyPlugin> plugins,
                                 PrecomputedFactorStore precomputedStore,
                                 StockInfoIndex index,
                                 KlineStore klineStore,
                                 FactorEngine factorEngine) {
        this.plugins = plugins;
        this.ctx = new SelfCheckContext() {
            @Override public PrecomputedFactorStore precomputedStore() { return precomputedStore; }
            @Override public StockInfoIndex index() { return index; }
            @Override public KlineStore klineStore() { return klineStore; }
            @Override public FactorEngine factorEngine() { return factorEngine; }
            @Override public java.time.LocalDate latestFactorDate() {
                return precomputedStore.latestAvailableDate().orElse(null);
            }
            @Override public List<String> sampleCodes() {
                var codes = index.allCnCodes();
                return codes.size() <= 20 ? codes : codes.subList(0, 20);
            }
        };
    }

    /** 全插件快速自检（5 分钟 TTL 缓存）。 */
    public synchronized Map<String, SelfCheckResult> quickChecks() {
        var cached = quickCache;
        if (cached != null && System.currentTimeMillis() - quickCacheAt < TTL_MS) {
            return cached;
        }
        var result = runAll(false);
        quickCache = result;
        quickCacheAt = System.currentTimeMillis();
        return result;
    }

    /** 全插件完整自检（强制重跑，分钟级）。 */
    public Map<String, SelfCheckResult> fullChecks() {
        return runAll(true);
    }

    /** 指定策略当前是否被禁用（自检静态错误）。 */
    public boolean isDisabled(String strategyId) {
        var r = quickChecks().get(StrategyPlugin.canonicalId(strategyId));
        return r != null && !r.ok();
    }

    /** 全部被禁用（静态错误）的策略 id。 */
    public List<String> disabledIds() {
        return quickChecks().entrySet().stream()
            .filter(e -> !e.getValue().ok())
            .map(Map.Entry::getKey)
            .toList();
    }

    private Map<String, SelfCheckResult> runAll(boolean full) {
        var out = new LinkedHashMap<String, SelfCheckResult>();
        for (var plugin : plugins) {
            try {
                out.put(plugin.id(), full ? plugin.fullCheck(ctx) : plugin.quickCheck(ctx));
            } catch (Exception e) {
                out.put(plugin.id(), SelfCheckResult.failed("自检异常: " + e.getMessage()));
            }
        }
        return out;
    }
}