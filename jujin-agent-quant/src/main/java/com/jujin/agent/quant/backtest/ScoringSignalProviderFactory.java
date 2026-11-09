package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.MarketDailyStore;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import com.jujin.agent.quant.factor.FactorEngine;
import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;

/**
 * 评分信号提供者工厂 — 注入已绑定服务，运行时只传策略。
 *
 * <p>消除 BacktestRun 中手动 {@code new ScoringSignalProvider(...)} 绕过 IoC 的问题。
 */
public final class ScoringSignalProviderFactory {

    private final StockInfoIndex stockInfoIndex;
    private final KlineStore klineStore;
    private final FinDataStore finDataStore;
    private final SectorHeatService sectorHeatService;
    private final PrecomputedFactorStore precomputedStore;
    private final MarketDailyStore marketStore;
    private final FactorEngine factorEngine;
    private final int cacheMaxDays;

    @Inject
    public ScoringSignalProviderFactory(StockInfoIndex stockInfoIndex,
                                         KlineStore klineStore,
                                         FinDataStore finDataStore,
                                         SectorHeatService sectorHeatService,
                                         PrecomputedFactorStore precomputedStore,
                                         MarketDailyStore marketStore,
                                         FactorEngine factorEngine,
                                         @Symbol("${agent.cache.max-days:7}") int cacheMaxDays) {
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.sectorHeatService = sectorHeatService;
        this.precomputedStore = precomputedStore;
        this.marketStore = marketStore;
        this.factorEngine = factorEngine;
        this.cacheMaxDays = cacheMaxDays;
    }

    public ScoringSignalProvider create(StrategyPlugin plugin) {
        return create(plugin, java.util.Map.of());
    }

    /** 创建评分源并带上本次回测的参数覆盖（形态还原门控阈值等）。 */
    public ScoringSignalProvider create(StrategyPlugin plugin, java.util.Map<String, Double> overrides) {
        return new ScoringSignalProvider(plugin, stockInfoIndex, klineStore,
            finDataStore, sectorHeatService, precomputedStore, marketStore, factorEngine)
            .withCacheMaxDays(cacheMaxDays)
            .withOverrides(overrides)
            .withScoreRefreshInterval(plugin.scoreRefreshInterval());
    }
}
