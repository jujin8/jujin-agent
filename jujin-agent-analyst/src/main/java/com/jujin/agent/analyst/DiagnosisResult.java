package com.jujin.agent.analyst;

import com.jujin.agent.data.StockInfo;

import java.math.BigDecimal;
import java.util.List;

/** Structured output from the diagnosis pipeline. */
public record DiagnosisResult(
    String ticker,
    String tickerName,
    String date,
    Decision decision,
    BigDecimal confidence,
    String reasoning,
    List<AnalystReport> analystReports,
    String debateSummary,
    // ── Phase 2: Investment plan + Trader ──────────────
    String investmentPlan,
    String tradingPlan,
    // ── Phase 3: Risk debate ──────────────────────────
    String riskDebateSummary,
    // ── Phase 4: Position sizing ──────────────────────
    BigDecimal position,        // 0-100, percentage of portfolio
    // ── PM structured output ──────────────────────────
    String risk,                // 核心风险（PM 输出）
    String exitPlan,            // 退出计划（PM 输出）
    String stockholdersPlan,    // 建仓方案（PM 输出）
    // ── StockInfo metadata ────────────────────────────
    StockInfo stockInfo         // 股票分类元数据（交易所/板块/行业/概念），可选
) {
    public DiagnosisResult {
        if (position == null) position = BigDecimal.ZERO;
        if (confidence == null) confidence = BigDecimal.ZERO;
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
            java.time.LocalDate.now().toString(),
            Decision.HOLD, BigDecimal.ZERO,
            error != null ? "诊断失败: " + error : "诊断失败: 未知错误",
            List.of(), "", "", "", "", BigDecimal.ZERO, "", "", "", null);
    }
}
