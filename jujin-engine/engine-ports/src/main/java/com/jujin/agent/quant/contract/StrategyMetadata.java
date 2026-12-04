package com.jujin.agent.quant.contract;

/** judgment/账本需要的策略元数据；完整 StrategyPlugin 是它的实现。 */
public interface StrategyMetadata {

    String id();

    int suggestedDays();

    String benchmarkCode();

    static String canonicalId(String strategyId) {
        return strategyId == null ? "" : strategyId.toLowerCase().strip();
    }
}
