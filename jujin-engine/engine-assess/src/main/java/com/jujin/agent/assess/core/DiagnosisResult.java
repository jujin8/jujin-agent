package com.jujin.agent.assess.core;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.storage.StockInfo;

import java.math.BigDecimal;
import java.util.List;

/** Structured output from the diagnosis pipeline. */
public record DiagnosisResult(
    String ticker,
    String tickerName,
    String date,
    Decision decision,
    /** PM 原始自评置信度 0-100；保留用于历史校准与审计。 */
    BigDecimal confidence,
    /** 经历史回填校准后的置信度；未校准时等于 {@link #confidence}。 */
    BigDecimal calibratedConfidence,
    boolean calibrationApplied,
    int calibrationSamples,
    String reasoning,
    List<AnalystReport> analystReports,
    String debateSummary,
    // ── Phase 2: Investment plan + Trader ──────────────
    String investmentPlan,
    String tradingPlan,
    // ── Phase 3: Risk debate ──────────────────────────
    String riskDebateSummary,
    // ── Phase 4: Position sizing ──────────────────────
    /** 0-100，面向**新仓**的目标仓位；HOLD/UNDERWEIGHT/SELL 恒为 0，不代表现有持仓。 */
    BigDecimal position,
    // ── PM structured output ──────────────────────────
    String risk,                // 核心风险（PM 输出）
    String exitPlan,            // 退出计划（PM 输出）
    String stockholdersPlan,    // 建仓方案（PM 输出）
    // ── StockInfo metadata ────────────────────────────
    StockInfo stockInfo,        // 股票分类元数据（交易所/板块/行业/概念），可选
    /**
     * **结构化失效条件**（JSON 数组文本，如
     * {@code [{"kind":"price_below","value":"21.0","window":"30d","why":"..."}]}）。
     *
     * <p>为什么落进结果而不是只留在 {@code FlowContext}：
     * 它是"什么条件下这条判断该被推翻"的唯一机器可用表达 —— 只有进结果，
     * 才能被自动建预警、跑对照回测、写进账本做复盘。留在 ctx 里等于出了这次运行就没了。
     */
    String invalidation,
    /**
     * 本次诊断是否因**数据不足**降级（早停）。
     *
     * <p>与 {@link Decision#HOLD} 的区别是语义：HOLD 是"看过之后判断该持有"，
     * degraded 是"**没资格判断**"。混为一个是账本污染源 —— 会把"没结论"记成"看空但没跌"。
     */
    boolean degraded,
    /** 降级原因（人读；degraded=false 时为空串）。 */
    String degradedReason
) {
    public DiagnosisResult {
        if (position == null) position = BigDecimal.ZERO;
        if (confidence == null) confidence = BigDecimal.ZERO;
        if (calibratedConfidence == null) calibratedConfidence = confidence;
        if (calibrationSamples < 0) calibrationSamples = 0;
        if (invalidation == null || invalidation.isBlank()) invalidation = "[]";
        if (degradedReason == null) degradedReason = "";
    }

    /**
     * 旧调用的便捷构造：没有校准结果时，校准值等于原始值。
     * 测试和旧反序列化点使用；实时管线使用带 calibration 字段的 canonical 构造。
     */
    public DiagnosisResult(String ticker, String tickerName, String date, Decision decision,
                           BigDecimal confidence, String reasoning,
                           List<AnalystReport> analystReports, String debateSummary,
                           String investmentPlan, String tradingPlan, String riskDebateSummary,
                           BigDecimal position, String risk, String exitPlan,
                           String stockholdersPlan, StockInfo stockInfo,
                           String invalidation, boolean degraded, String degradedReason) {
        this(ticker, tickerName, date, decision, confidence, confidence, false, 0,
            reasoning, analystReports, debateSummary, investmentPlan, tradingPlan,
            riskDebateSummary, position, risk, exitPlan, stockholdersPlan, stockInfo,
            invalidation, degraded, degradedReason);
    }

    /** 是否给出了至少一条可执行失效条件（`[]` / 空 视为没给）。 */
    public boolean hasInvalidation() {
        String t = invalidation == null ? "" : invalidation.strip();
        return !t.isEmpty() && !"[]".equals(t);
    }

    /** 5-tier rating matching TradingAgents-astock's PortfolioRating. */
    public enum Decision {
        BUY,
        OVERWEIGHT,
        HOLD,
        UNDERWEIGHT,
        SELL,
    }

    public record AnalystReport(
        String role,
        String summary,
        String sentiment,
        int confidence
    ) {}

    /** Creates a failed result — used when DAG execution throws. */
    public static DiagnosisResult failed(String ticker, String market, String error) {
        return new DiagnosisResult(
            ticker, ticker + "@" + market,
            MarketTime.today().toString(),
            Decision.HOLD, BigDecimal.ZERO,
            error != null ? "诊断失败: " + error : "诊断失败: 未知错误",
            List.of(), "", "", "", "", BigDecimal.ZERO, "", "", "", null, "[]", true, "诊断执行失败");
    }
}
