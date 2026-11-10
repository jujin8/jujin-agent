package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.core.KEY;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.indicator.TechnicalSummary;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:pm} 节点的类型安全读取契约 —— **纯数据视图**。
 *
 * <p>只声明 {@code finalDecide} 真正需要从 FlowContext 读取的 KEY，不做任何拼装。
 * 提示词装配在 {@link com.jujin.agent.analyst.render.PmPrompt}：
 * 装配要调用 {@code analyst.analyst} 的提取器，而契约类型不该认识它们
 * （那会形成 {@code analyst.analyst ↔ analyst.contract} 的包级环）。
 */
public final class PmInput {

    private final FlowContext ctx;

    public PmInput(FlowContext ctx) {
        this.ctx = ctx;
    }

    // ── 原子读取器 ───────────────────────────────────────

    public Market market() { return ctx.getAs(KEY.MARKET); }
    public String code()   { return ctx.getAs(KEY.CODE); }

    public String styleCtx() {
        return ctx.getOrDefault(KEY.INVEST_STYLE_CTX, "");
    }

    public String investStyleId() {
        return ctx.getOrDefault(KEY.INVEST_STYLE_ID, "value");
    }

    public TechnicalSummary technicalSummary() {
        return ctx.getAs(KEY.TECHNICAL_SUMMARY);
    }

    public String quotePe()    { return ctx.getAs(KEY.QUOTE_PE); }
    public String quotePeTtm() { return ctx.getAs(KEY.QUOTE_PE_TTM); }
    public String quotePb()    { return ctx.getAs(KEY.QUOTE_PB); }

    public String structuredFinancials() { return ctx.getAs(KEY.STRUCTURED_FINANCIALS); }
    public String volatilityMetrics()   { return ctx.getOrDefault(KEY.VOLATILITY_METRICS, ""); }
    public String thesis()              { return ctx.getAs(KEY.THESIS); }

    public String investmentPlan()      { return ctx.getOrDefault(KEY.INVESTMENT_PLAN, ""); }
    public String planHorizon()         { return ctx.getOrDefault(KEY.LLM_PLAN_HORIZON, ""); }
    public String planRiskReward()      { return ctx.getOrDefault(KEY.LLM_PLAN_RISK_REWARD, ""); }
    public String traderPlan()          { return ctx.getOrDefault(KEY.TRADER_PLAN, ""); }

    // ── 组合构建 ────────────────────────────────────────
}
