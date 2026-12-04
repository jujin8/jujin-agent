package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.agent.market.index.StockCatalogPort;
import com.jujin.agent.quant.factor.FactorEngine;
import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.FactorStorePort;
import com.jujin.agent.storage.port.MarketSnapshotPort;
import com.jujin.agent.storage.port.FundamentalPort;

/**
 * 评分信号提供者工厂 — 注入已绑定服务，运行时只传策略。
 *
 * <p>消除 BacktestRun 中手动 {@code new ScoringSignalProvider(...)} 绕过 IoC 的问题。
 */
public final class ScoringSignalProviderFactory {

    private final StockCatalogPort stockInfoIndex;
    private final KlineReadPort klineStore;
    private final FundamentalPort finDataStore;
    private final SectorHeatService sectorHeatService;
    private final FactorStorePort precomputedStore;
    private final MarketSnapshotPort marketStore;
    private final FactorEngine factorEngine;
    private final int cacheMaxDays;

    @Inject
    public ScoringSignalProviderFactory(StockCatalogPort stockInfoIndex,
                                         KlineReadPort klineStore,
                                         FundamentalPort finDataStore,
                                         SectorHeatService sectorHeatService,
                                         FactorStorePort precomputedStore,
                                         MarketSnapshotPort marketStore,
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



    /**
     * 同上，另带**本轮交易参数**（{@code topN} 覆盖后的 {@code TradeParams}）。
     *
     * @param trade null = 用策略默认参数
     */
    public ScoringSignalProvider create(StrategyPlugin plugin, java.util.Map<String, Double> overrides,
                                        com.jujin.agent.quant.contract.StrategyParams.TradeParams trade) {
        return new ScoringSignalProvider(plugin, stockInfoIndex, klineStore,
            finDataStore, sectorHeatService, precomputedStore, marketStore, factorEngine, trade)
            .withAppDir(com.jujin.agent.storage.StoragePaths.home())
            .withCacheMaxDays(cacheMaxDays)
            .withOverrides(overrides)
            .withScoreRefreshInterval(plugin.scoreRefreshInterval());
    }
}
