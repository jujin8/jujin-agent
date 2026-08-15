package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.TradingStrategy;
import com.jujin.agent.quant.backtest.StrategyParams;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.MarketDailyStore;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import com.jujin.agent.quant.FactorEngine;
import com.jujin.agent.quant.SectorHeatService;
import com.jujin.freeway.ioc.annotation.Inject;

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

    @Inject
    public ScoringSignalProviderFactory(StockInfoIndex stockInfoIndex,
                                         KlineStore klineStore,
                                         FinDataStore finDataStore,
                                         SectorHeatService sectorHeatService,
                                         PrecomputedFactorStore precomputedStore,
                                         MarketDailyStore marketStore,
                                         FactorEngine factorEngine) {
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.sectorHeatService = sectorHeatService;
        this.precomputedStore = precomputedStore;
        this.marketStore = marketStore;
        this.factorEngine = factorEngine;
    }

    public ScoringSignalProvider create(TradingStrategy strategy) {
        return new ScoringSignalProvider(strategy, stockInfoIndex, klineStore,
            finDataStore, sectorHeatService, precomputedStore, marketStore, factorEngine)
            .withScoreRefreshInterval(
                StrategyParams.defaultsFor(strategy.definition().id()).factor().scoreRefreshInterval());
    }
}
