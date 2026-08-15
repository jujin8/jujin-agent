package com.jujin.agent.quant.backtest;

import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.MarketDailyStore;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import com.jujin.freeway.ioc.annotation.Inject;

/**
 * K 线市场数据访问工厂 — 注入已绑定服务，运行时自定义 benchmark。
 *
 * <p>消除 BacktestRun 中手动 {@code new KlineMarketDataAccess(...)} 绕过 IoC 的问题。
 * 原有的 {@link KlineMarketDataAccess#KlineMarketDataAccess(KlineStore, PrecomputedFactorStore)}
 * IoC 绑定（默认 benchmark 000905）保持不变，供不需要自定义 benchmark 的场景使用。
 */
public final class KlineMarketDataAccessFactory {

    private final KlineStore klineStore;
    private final PrecomputedFactorStore precomputedStore;
    private final MarketDailyStore marketStore;

    @Inject
    public KlineMarketDataAccessFactory(KlineStore klineStore,
                                         PrecomputedFactorStore precomputedStore,
                                         MarketDailyStore marketStore) {
        this.klineStore = klineStore;
        this.precomputedStore = precomputedStore;
        this.marketStore = marketStore;
    }

    public KlineMarketDataAccess create() {
        return new KlineMarketDataAccess(klineStore, precomputedStore, marketStore);
    }
}
