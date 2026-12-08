package com.jujin.agent.local.http.setup;

import com.jujin.agent.local.market.index.StockInfoIndex;
import com.jujin.freeway.ioc.annotation.Inject;

/** 交易股票索引的当前规模。 */
public final class StockInfoIndexSize implements StockIndexSize {

    private final StockInfoIndex index;

    @Inject
    public StockInfoIndexSize(StockInfoIndex index) {
        this.index = index;
    }

    @Override
    public int size() {
        return index.size();
    }
}
