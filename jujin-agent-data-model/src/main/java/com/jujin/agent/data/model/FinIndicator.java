package com.jujin.agent.data.model;

/**
 * 财务指标数据载体 — 从 FundamentalsClient 提取，消除 data-store → data-client 横向依赖。
 */
public record FinIndicator(
    String reportDate,
    String reportType,
    Double revenue,
    Double revenueYoy,
    Double netProfit,
    Double netProfitYoy,
    Double grossMargin,
    Double netMargin,
    Double roe,
    Double roa,
    Double eps,
    Double bps,
    Double debtRatio,
    Double currentRatio,
    Double opCashFlowPerShare,
    Double totalAssets,
    Double totalEquity
) {}
