package com.jujin.agent.assess.contract;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.storage.Market;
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

    public int qualityFailures() {
        Integer f = ctx.getAs(KEY.QUALITY_FAILURE_COUNT);
        return f != null ? f : 0;
    }

    public String structuredFinancials() { return ctx.getAs(KEY.STRUCTURED_FINANCIALS); }
    public String styleCtx()            { return ctx.getAs(KEY.INVEST_STYLE_CTX); }
}
