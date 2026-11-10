package com.jujin.agent.assess.contract;

import com.jujin.agent.assess.core.KEY;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:assumptions} 节点的类型安全读取契约。
 */
public final class AssumptionsInput {

    private final FlowContext ctx;

    public AssumptionsInput(FlowContext ctx) {
        this.ctx = ctx;
    }

    public String code()  { return ctx.getAs(KEY.CODE); }
    public String thesis() { return ctx.getAs(KEY.THESIS); }
}
