package com.jujin.agent.assess.contract;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.storage.Market;
import com.jujin.agent.indicators.TechnicalSummary;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:plan} 节点的类型安全读取契约。
 *
 * <p>仅声明 {@code makePlan} 真正需要从 FlowContext 读取的 KEY。
 * 当 {@code makePlan} 被提取到独立类时，本类一并迁移。
 *
 * <p>上下文文本的装配在 {@link com.jujin.agent.assess.render.PlanPrompt}，
 * 本类只负责从 FlowContext 读取原始值。
 */
public final class PlanInput {

    private final FlowContext ctx;
    private final TechnicalSummary ts;

    public PlanInput(FlowContext ctx) {
        this.ctx = ctx;
        this.ts = ctx.getAs(KEY.TECHNICAL_SUMMARY);
    }

    // ── 原子读取器 ───────────────────────────────────────

    public Market market() { return ctx.getAs(KEY.MARKET); }

    public String styleCtx() {
        return ctx.getOrDefault(KEY.INVEST_STYLE_CTX, "");
    }

    public TechnicalSummary technicalSummary() { return ts; }

    public String quotePe() { return ctx.getAs(KEY.QUOTE_PE); }

    public String quotePeTtm() { return ctx.getAs(KEY.QUOTE_PE_TTM); }

    public String quotePb() { return ctx.getAs(KEY.QUOTE_PB); }

    public String thesis() { return ctx.getAs(KEY.THESIS); }

    public String debateArgument(String side, int round) {
        return ctx.getAs(KEY.debate_argument(side, round));
    }
}
