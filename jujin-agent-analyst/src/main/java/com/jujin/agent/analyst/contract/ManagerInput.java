package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.KEY;
import com.jujin.agent.data.Market;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:manager} 节点的类型安全读取契约。
 */
public final class ManagerInput {

    private final FlowContext ctx;

    public ManagerInput(FlowContext ctx) {
        this.ctx = ctx;
    }

    public String code()       { return ctx.getAs(KEY.CODE); }
    public Market market()     { return ctx.getAs(KEY.MARKET); }
    public Object dataSession() { return ctx.getAs(KEY.DATA_SESSION); }
}
