package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.*;
import com.jujin.agent.analyst.debate.*;
import com.jujin.agent.analyst.analyst.AssumptionExtractor;
import com.jujin.agent.analyst.analyst.CatalystHunter;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.indicator.TechnicalSummary;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:pm} 节点的类型安全读取契约。
 *
 * <p>仅声明 {@code finalDecide} 真正需要从 FlowContext 读取的 KEY。
 * 当 {@code finalDecide} 提取到独立类时，本类一并迁移。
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

    /**
     * 构建传给 LLM 的完整决策上下文。
     * 整合行情、估值、财务、风险、论点、记忆、计划、交易方案、辩论摘要。
     */
    public String buildDecisionInput(DiagnosisMemory memory,
                                      int debateRounds, int riskRounds,
                                      boolean debateCompress,
                                      InvestStyleProfile investStyle) {
        StringBuilder full = new StringBuilder();

        // 行情
        var ts = technicalSummary();
        if (ts != null) {
            full.append("=== 当前行情 ===\n最新收盘: ").append(ts.latestClose())
                .append(" | 5日涨跌: ").append(ts.chg5d()).append("%")
                .append(" | 60日最高: ").append(ts.high60d())
                .append(" | 60日最低: ").append(ts.low60d()).append("\n");
            String pe = quotePe();
            String ttm = quotePeTtm();
            String pb = quotePb();
            if (pe != null && !pe.isBlank())
                full.append("PE(静): ").append(pe)
                    .append(ttm != null && !ttm.isBlank() ? " | PE(TTM): " + ttm : "")
                    .append(pb != null && !pb.isBlank() ? " | PB: " + pb : "")
                    .append("\n");
            full.append("\n");
        }

        // 结构化财务
        String fin = structuredFinancials();
        if (fin != null && !fin.isBlank()) full.append(fin).append('\n');

        // 风险 + 论点
        appendSection(full, "风险量化指标", volatilityMetrics());
        appendSection(full, "投资论点", thesis());

        // 诊断记忆（历史准确率 + 过去判断反思）
        if (memory != null) {
            String sid = investStyleId();
            String c = code();
            appendText(full, memory.getPastContextForPrompt(c, sid));
            appendText(full, memory.getPastContextFull(c, sid));
            appendText(full, memory.getCalibrationContext(c, sid));
        }

        // 观察员
        appendText(full, Observer.buildContext(ctx));

        // 计划 + 交易
        appendSection(full, "投资计划", investmentPlan());
        String horizon = planHorizon();
        if (!horizon.isBlank())
            full.append("[计划持仓周期: ").append(horizon)
                .append(" | 风格要求: ").append(investStyle.time().defaultHorizon()).append("]\n");
        String rr = planRiskReward();
        if (!rr.isBlank()) full.append("[风险收益比: ").append(rr).append("]\n");
        appendSection(full, "交易方案", traderPlan());

        // 辩论摘要
        appendText(full, DebateSummarizer.summarizeRisk(ctx, riskRounds, debateCompress));
        appendText(full, DebateSummarizer.summarizeDebate(ctx, debateRounds, debateCompress));

        // 假设 + 中立 + 催化
        appendText(full, AssumptionExtractor.buildContext(ctx));
        appendText(full, DebateNeutral.buildContext(ctx));
        appendText(full, CatalystHunter.buildContext(ctx));

        return full.toString();
    }

    private static void appendSection(StringBuilder sb, String title, String body) {
        if (body == null || body.isBlank()) return;
        sb.append("=== ").append(title).append(" ===\n").append(body).append("\n\n");
    }

    private static void appendText(StringBuilder sb, String text) {
        if (text != null && !text.isBlank()) sb.append(text).append("\n");
    }
}
