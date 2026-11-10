package com.jujin.agent.quant.backtest;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.MarketSnapshotPort;

/**
 * K 线市场数据访问工厂 — 注入已绑定服务，运行时自定义 benchmark。
 *
 * <p>消除 BacktestRun 中手动 {@code new KlineMarketDataAccess(...)} 绕过 IoC 的问题。
 */
public final class KlineMarketDataAccessFactory {

    private final KlineReadPort klineStore;
    private final MarketSnapshotPort marketStore;

    @Inject
    public KlineMarketDataAccessFactory(KlineReadPort klineStore, MarketSnapshotPort marketStore) {
        this.klineStore = klineStore;
        this.marketStore = marketStore;
    }

    public KlineMarketDataAccess create() {
        return new KlineMarketDataAccess(klineStore, marketStore);
    }
}
