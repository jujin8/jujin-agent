package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.core.KEY;
import com.jujin.agent.data.Market;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:collect} 节点的类型安全读取契约。
 */
public final class CollectInput {

    private final FlowContext ctx;

    public CollectInput(FlowContext ctx) {
        this.ctx = ctx;
    }

    public String code()       { return ctx.getAs(KEY.CODE); }
    public Market market()     { return ctx.getAs(KEY.MARKET); }
    public String backtestDate() { return ctx.getAs(KEY.BACKTEST_DATE); }
}
