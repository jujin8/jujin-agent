package com.jujin.agent.assess.contract;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:trader} 节点的类型安全读取契约。
 *
 * <p>仅声明 {@code trade} 真正需要从 FlowContext 读取的 KEY。
 * 上下文文本的装配在 {@link com.jujin.agent.assess.render.TraderPrompt}。
 */
public final class TraderInput {

    private final FlowContext ctx;

    public TraderInput(FlowContext ctx) {
        this.ctx = ctx;
    }

    public Market market() { return ctx.getAs(KEY.MARKET); }

    public String styleCtx() {
        return ctx.getOrDefault(KEY.INVEST_STYLE_CTX, "");
    }

    /** 投资计划正文，回退到投资论点。 */
    public String planOrThesis() {
        String plan = ctx.getAs(KEY.INVESTMENT_PLAN);
        if (plan != null) return plan;
        return ctx.getAs(KEY.THESIS);
    }

    public String entryRange() { return ctx.getAs(KEY.LLM_PLAN_ENTRY_RANGE); }
    public String stopLoss()   { return ctx.getAs(KEY.LLM_PLAN_STOP_LOSS); }
    public String target()     { return ctx.getAs(KEY.LLM_PLAN_TARGET); }
    public String horizon()    { return ctx.getAs(KEY.LLM_PLAN_HORIZON); }
}
