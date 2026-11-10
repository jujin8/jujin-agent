package com.jujin.agent.assess.contract;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.storage.Market;
import com.jujin.agent.data.indicator.TechnicalSummary;
import com.jujin.freeway.flow.FlowContext;

/**
 * {@code core:plan} 节点的类型安全读取契约。
 *
 * <p>仅声明 {@code makePlan} 真正需要从 FlowContext 读取的 KEY。
 * 当 {@code makePlan} 被提取到独立类时，本类一并迁移。
 *
 * <p>使用方式：
 * <pre>{@code
 * var input = new PlanInput(ctx);
 * String context = input.buildContext(debateRounds, riskRounds);
 * }</pre>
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

    // ── 组合构建 ────────────────────────────────────────

    /**
     * 构建 plan 节点自身的上下文文本（行情、估值、论点、辩论轮次）。
     * 调用方在外部追加 DebateNeutral/Observer/CatalystHunter 的上下文。
     */
    public String buildContext(int debateRounds) {
        var sb = new StringBuilder();
        appendMarketSection(sb);
        appendValuationSection(sb);
        appendThesisSection(sb);
        appendDebateRounds(sb, debateRounds);
        return sb.toString();
    }

    private void appendMarketSection(StringBuilder sb) {
        if (ts != null) {
            sb.append("=== 实时行情(基于此价格制定计划!) ===\n");
            sb.append("当前价格: ").append(ts.latestClose()).append("\n");
            sb.append("60日最高: ").append(ts.high60d()).append(" | 60日最低: ").append(ts.low60d()).append("\n");
            sb.append("20日均价: ").append(ts.ma20()).append(" | 最近成交量: ").append(ts.latestVolume()).append("\n");
            sb.append("RSI(14): ").append(ts.rsi14()).append("\n");
            sb.append("近期支撑: ").append(ts.support()).append(" | 近期阻力: ").append(ts.resistance()).append("\n\n");
        }
    }

    private void appendValuationSection(StringBuilder sb) {
        String pe = quotePe();
        if (pe != null && !pe.isBlank()) {
            sb.append("=== 实时估值 (当前报价) ===\n");
            sb.append("PE(静): ").append(pe);
            String ttm = quotePeTtm();
            if (ttm != null && !ttm.isBlank()) sb.append(" | PE(TTM): ").append(ttm);
            String pb = quotePb();
            if (pb != null && !pb.isBlank()) sb.append(" | PB: ").append(pb);
            sb.append("\n\n");
        }
    }

    private void appendThesisSection(StringBuilder sb) {
        String t = thesis();
        sb.append("投资论点:\n").append(t != null ? t : "无").append("\n\n");
    }

    private void appendDebateRounds(StringBuilder sb, int debateRounds) {
        sb.append("=== 多轮辩论 ===\n");
        for (int r = 0; r < debateRounds; r++) {
            String ba = debateArgument("bull", r);
            String bea = debateArgument("bear", r);
            sb.append("\n第").append(r + 1).append("轮:\n");
            sb.append("多方: ").append(ba != null ? ba : "无").append("\n");
            sb.append("空方: ").append(bea != null ? bea : "无").append("\n");
        }
    }
}
