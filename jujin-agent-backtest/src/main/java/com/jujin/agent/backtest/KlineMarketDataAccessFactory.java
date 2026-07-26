package com.jujin.agent.backtest;

import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import com.jujin.agent.strategy.SectorHeatService;
import com.jujin.freeway.ioc.annotation.Inject;

/**
 * K 线市场数据访问工厂 — 注入已绑定服务，运行时自定义 benchmark。
 *
 * <p>消除 BacktestRun 中手动 {@code new KlineMarketDataAccess(...)} 绕过 IoC 的问题。
 * 原有的 {@link KlineMarketDataAccess#KlineMarketDataAccess(KlineStore, StockInfoIndex, SectorHeatService, PrecomputedFactorStore)}
 * IoC 绑定（默认 benchmark 000905）保持不变，供不需要自定义 benchmark 的场景使用。
 */
public final class KlineMarketDataAccessFactory {

    private final KlineStore klineStore;
    private final StockInfoIndex stockInfoIndex;
    private final SectorHeatService sectorHeatService;
    private final PrecomputedFactorStore precomputedStore;

    @Inject
    public KlineMarketDataAccessFactory(KlineStore klineStore,
                                         StockInfoIndex stockInfoIndex,
                                         SectorHeatService sectorHeatService,
                                         PrecomputedFactorStore precomputedStore) {
        this.klineStore = klineStore;
        this.stockInfoIndex = stockInfoIndex;
        this.sectorHeatService = sectorHeatService;
        this.precomputedStore = precomputedStore;
    }

    public KlineMarketDataAccess create(String benchmarkCode) {
        return new KlineMarketDataAccess(klineStore, stockInfoIndex,
            sectorHeatService, benchmarkCode, precomputedStore);
    }
}
