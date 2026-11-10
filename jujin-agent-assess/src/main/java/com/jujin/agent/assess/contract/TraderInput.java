package com.jujin.agent.assess.contract;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:trader} 节点的类型安全读取契约。
 *
 * <p>仅声明 {@code trade} 真正需要从 FlowContext 读取的 KEY。
 * 当 {@code trade} 提取到独立类时，本类一并迁移。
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

    /**
     * 构建传给 LLM 的输入上下文。
     * 包含投资计划/论点 + 结构化计划参数。
     */
    public String buildInput() {
        var sb = new StringBuilder();
        sb.append(planOrThesis());

        String er = entryRange();
        String sl = stopLoss();
        String t = target();
        String h = horizon();
        if ((er != null && !er.isBlank()) || (sl != null && !sl.isBlank())) {
            sb.append("\n\n=== 计划参数（结构化，优先使用） ===");
            if (er != null && !er.isBlank()) sb.append("\n入场区间: ").append(er);
            if (sl != null && !sl.isBlank()) sb.append("\n止损价: ").append(sl);
            if (t != null && !t.isBlank())   sb.append("\n目标价: ").append(t);
            if (h != null && !h.isBlank())   sb.append("\n持仓周期: ").append(h);
        }
        return sb.toString();
    }
}
