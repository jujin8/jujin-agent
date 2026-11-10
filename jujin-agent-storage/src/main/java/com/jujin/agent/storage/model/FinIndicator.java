package com.jujin.agent.storage.model;

/**
 * 财务指标数据载体 — 从 FundamentalsClient 提取，消除 data-store → data-client 横向依赖。
 */
public record FinIndicator(
    String reportDate,
    String noticeDate,      // 真实公告/披露日期(东财 NOTICE_DATE); null=未知回退估算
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
