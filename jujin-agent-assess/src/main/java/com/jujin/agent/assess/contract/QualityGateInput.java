package com.jujin.agent.assess.contract;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:quality_gate} 节点的类型安全读取契约。
 */
public final class QualityGateInput {

    private final FlowContext ctx;

    public QualityGateInput(FlowContext ctx) {
        this.ctx = ctx;
    }

    public String code()   { return ctx.getAs(KEY.CODE); }
    public Market market() { return ctx.getAs(KEY.MARKET); }
}
