package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.*;
import com.jujin.agent.analyst.analyst.CatalystHunter;
import com.jujin.agent.analyst.debate.DebateNeutral;
import com.jujin.agent.analyst.debate.Observer;
import com.jujin.agent.data.Market;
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
     * 构建传给 LLM 的完整上下文文本。
     * 包含行情、估值、投资论点、多轮辩论、中立评审、观察员、催化事件。
     */
    public String buildContext(int debateRounds, int riskRounds) {
        var sb = new StringBuilder();

        // 实时行情
        if (ts != null) {
            sb.append("=== 实时行情(基于此价格制定计划!) ===\n");
            sb.append("当前价格: ").append(ts.latestClose()).append("\n");
            sb.append("60日最高: ").append(ts.high60d()).append(" | 60日最低: ").append(ts.low60d()).append("\n");
            sb.append("20日均价: ").append(ts.ma20()).append(" | 最近成交量: ").append(ts.latestVolume()).append("\n");
            sb.append("RSI(14): ").append(ts.rsi14()).append("\n");
            sb.append("近期支撑: ").append(ts.support()).append(" | 近期阻力: ").append(ts.resistance()).append("\n\n");
        }

        // 实时估值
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

        // 投资论点
        String t = thesis();
        sb.append("投资论点:\n").append(t != null ? t : "无").append("\n\n");

        // 多轮辩论
        sb.append("=== 多轮辩论 ===\n");
        for (int r = 0; r < debateRounds; r++) {
            String ba = debateArgument("bull", r);
            String bea = debateArgument("bear", r);
            sb.append("\n第").append(r + 1).append("轮:\n");
            sb.append("多方: ").append(ba != null ? ba : "无").append("\n");
            sb.append("空方: ").append(bea != null ? bea : "无").append("\n");
        }

        // 中立 + 观察员 + 催化
        appendPrefix(sb, "=== 中立方裁判 ===", DebateNeutral.buildContext(ctx));
        appendPrefix(sb, "=== 观察员 ===", Observer.buildContext(ctx));
        appendPrefix(sb, "=== 催化事件 ===", CatalystHunter.buildContext(ctx));

        return sb.toString();
    }

    private static void appendPrefix(StringBuilder sb, String prefix, String body) {
        if (body != null && !body.isBlank()) {
            sb.append('\n').append(prefix).append('\n').append(body).append('\n');
        }
    }
}
