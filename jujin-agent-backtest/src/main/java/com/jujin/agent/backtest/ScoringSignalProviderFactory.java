package com.jujin.agent.backtest;

import com.jujin.agent.backtest.trade.TradingStrategy;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import com.jujin.agent.strategy.SectorHeatService;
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

    @Inject
    public ScoringSignalProviderFactory(StockInfoIndex stockInfoIndex,
                                         KlineStore klineStore,
                                         FinDataStore finDataStore,
                                         SectorHeatService sectorHeatService,
                                         PrecomputedFactorStore precomputedStore) {
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.sectorHeatService = sectorHeatService;
        this.precomputedStore = precomputedStore;
    }

    public ScoringSignalProvider create(TradingStrategy strategy) {
        return new ScoringSignalProvider(strategy, stockInfoIndex, klineStore,
            finDataStore, sectorHeatService, precomputedStore);
    }
}
