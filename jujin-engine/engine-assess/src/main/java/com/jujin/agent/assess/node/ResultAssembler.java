package com.jujin.agent.assess.node;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.assess.core.NodeOutput;

import com.jujin.agent.assess.core.RoleCatalog;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.assess.core.DiagnosisResult;

import com.jujin.agent.assess.core.DiagnosisResult.AnalystReport;
import com.jujin.agent.assess.core.DiagnosisResult.Decision;
import com.jujin.agent.assess.render.ContextBlocks;
import com.jujin.agent.storage.StockInfo;
import com.jujin.freeway.flow.FlowContext;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 诊断结果组装器 — 从 FlowContext 构建 {@link DiagnosisResult}。
 *
 * <p>纯函数：无状态，不注入外部依赖。仅从 FlowContext 读取 key 拼接结果。
 */
public final class ResultAssembler {

    private final int debateRounds;
    private final int riskRounds;

    public ResultAssembler(int debateRounds, int riskRounds) {
        this.debateRounds = debateRounds;
        this.riskRounds = riskRounds;
    }

    /** 从 FlowContext 构建完整诊断结果。 */
    public DiagnosisResult build(String code, FlowContext ctx, String mode) {
        boolean isLight = "light".equals(mode);
        boolean isFull = "full".equals(mode);

        Decision dec = switch (ctx.<String>getOrDefault(KEY.PM_DECISION, "HOLD").toUpperCase()) {
            case "BUY" -> Decision.BUY; case "OVERWEIGHT" -> Decision.OVERWEIGHT;
            case "UNDERWEIGHT" -> Decision.UNDERWEIGHT; case "SELL" -> Decision.SELL;
            default -> Decision.HOLD;
        };

        List<AnalystReport> reports = new ArrayList<>();
        for (var a : RoleCatalog.STANDARD.analysts()) {
            reports.add(new AnalystReport(a.id(),
                NodeOutput.output(ctx, a.id()),
                NodeOutput.sentiment(ctx, a.id()),
                NodeOutput.confidence(ctx, a.id())));
        }

        String debateText = buildDebateText(ctx, !isLight);
        String riskSummary = buildRiskSummary(ctx, isFull);
        String plan = ctx.<String>getOrDefault(KEY.INVESTMENT_PLAN, "");
        String trader = ctx.<String>getOrDefault(KEY.TRADER_PLAN, "");
        String posStr = ctx.<String>getOrDefault(KEY.PM_POSITION, "0");
        BigDecimal pos = posStr != null && !posStr.isBlank()
            ? new BigDecimal(posStr) : BigDecimal.ZERO;
        String exitPlanField = ctx.<String>getOrDefault(KEY.PM_EXIT_PLAN, "");
        String invalidation = ctx.<String>getOrDefault(KEY.PM_INVALIDATION, "[]");
        boolean degraded = "true".equals(ctx.getOrDefault(KEY.DEGRADED, "false"));

        // 计划/交易方案在 PM 之前生成；PmOutput 已把 HOLD/SELL 的 position 归零，
        // 这里再把可执行建仓文本收口成触发条件，避免报告出现“HOLD 0% 但分批建仓”。
        if (!degraded) {
            var settled = DecisionPlanConsistency.settle(
                dec, pos, plan, trader, invalidation, exitPlanField);
            plan = settled.investmentPlan();
            trader = settled.tradingPlan();
        }

        // asOf 前视防护：回测/历史模式结果日期用诊断日，而非今天
        LocalDate asOf = ctx.getAs(KEY.BACKTEST_DATE);
        String resultDate = (asOf != null ? asOf : MarketTime.today()).toString();
        String riskField = ctx.<String>getOrDefault(KEY.PM_RISK, "");
        String stockholdersPlanField = ctx.<String>getOrDefault(KEY.PM_STOCKHOLDERS_PLAN, "");
        // 结构化失效条件 + 降级标记：两样都必须进结果 ——
        // 只活在 ctx 里的话，出了这次运行就没了，下游（账本/预警/回测）用不上
        String degradedReason = ctx.<String>getOrDefault(KEY.DEGRADED_REASON, "");
        String rawConfidence = ctx.getOrDefault(KEY.PM_CONFIDENCE, "50");
        String calibratedConfidence = ctx.getOrDefault(
            KEY.PM_CONFIDENCE_CALIBRATED, rawConfidence);
        boolean calibrationApplied = Boolean.parseBoolean(
            ctx.getOrDefault(KEY.PM_CALIBRATION_APPLIED, "false"));
        int calibrationSamples = parseInt(
            ctx.getOrDefault(KEY.PM_CALIBRATION_SAMPLES, "0"), 0);
        return new DiagnosisResult(code, ctx.getAs(KEY.NAME), resultDate,
            dec, new BigDecimal(rawConfidence), new BigDecimal(calibratedConfidence),
            calibrationApplied, calibrationSamples,
            ctx.getOrDefault(KEY.PM_REASONING, ""),
            reports, debateText, plan, trader, riskSummary, pos,
            riskField, exitPlanField, stockholdersPlanField,
            ctx.<StockInfo>getAs(KEY.STOCK_INFO),
            invalidation, degraded, degradedReason);
    }

    // ── Debate / risk text builders ────────────────────────────

    private String buildSynthesisContext(FlowContext ctx) {
        StringBuilder synth = new StringBuilder();
        appendText(synth, ContextBlocks.neutral(ctx));
        appendText(synth, ContextBlocks.observer(ctx));
        return synth.toString();
    }

    private String buildDebateText(FlowContext ctx, boolean includeRounds) {
        String synth = buildSynthesisContext(ctx);
        if (!includeRounds) return synth + "(浅度诊断)";
        StringBuilder debate = new StringBuilder(synth);
        for (int r = 0; r < debateRounds; r++) {
            String ba = ctx.<String>getAs(KEY.debate_argument("bull", r));
            String bea = ctx.<String>getAs(KEY.debate_argument("bear", r));
            if (ba != null || bea != null) {
                debate.append("第").append(r + 1).append("轮:\n");
                debate.append("多方: ").append(ba).append("\n");
                debate.append("空方: ").append(bea != null ? bea : "无").append("\n\n");
            }
        }
        return debate.length() > synth.length() ? debate.toString() : synth + "(浅度诊断)";
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private String buildRiskSummary(FlowContext ctx, boolean includeRounds) {
        if (!includeRounds) return "";
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < riskRounds; r++) {
            sb.append("第").append(r + 1).append("轮:\n");
            sb.append("激进: ").append(ctx.<String>getOrDefault(KEY.risk_argument("aggressive", r), "")).append("\n");
            sb.append("保守: ").append(ctx.<String>getOrDefault(KEY.risk_argument("conservative", r), "")).append("\n");
            sb.append("中性: ").append(ctx.<String>getOrDefault(KEY.risk_argument("neutral", r), "")).append("\n\n");
        }
        return sb.toString();
    }

    private static void appendText(StringBuilder sb, String text) {
        if (text != null && !text.isBlank()) sb.append(text).append("\n");
    }
}
