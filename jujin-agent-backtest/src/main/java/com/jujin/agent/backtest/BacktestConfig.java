package com.jujin.agent.backtest;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 回测配置 — 时空边界 + 费用参数。
 */
public record BacktestConfig(
    LocalDate startDate,
    LocalDate endDate,
    double   initialCapital,     // 初始资金（默认 1.0 = 归一化）
    double   stampTax,           // 印花税
    double   commission,         // 佣金率
    double   slippage,           // 滑点
    String   benchmarkCode,      // 基准代码
    double   minCommission       // 单笔最低佣金（A 股 5 元，0=无下限）
) {
    public static final double DEFAULT_STAMP_TAX = 0.001;
    public static final double DEFAULT_COMMISSION = 0.00025;
    public static final double DEFAULT_SLIPPAGE = 0.001;
    public static final String DEFAULT_BENCHMARK = "000905"; // 中证500
    public static final double DEFAULT_MIN_COMMISSION = 5.0; // A 股最低 5 元

    public static BacktestConfig standard(LocalDate startDate, LocalDate endDate) {
        return new BacktestConfig(startDate, endDate, 1.0,
            DEFAULT_STAMP_TAX, DEFAULT_COMMISSION, DEFAULT_SLIPPAGE,
            DEFAULT_BENCHMARK, DEFAULT_MIN_COMMISSION);
    }

    public BacktestConfig {
        if (startDate == null || endDate == null)
            throw new IllegalArgumentException("startDate and endDate required");
        if (startDate.isAfter(endDate))
            throw new IllegalArgumentException("startDate after endDate: " + startDate + " > " + endDate);
        if (initialCapital <= 0) initialCapital = 1.0;
        if (commission < 0) commission = DEFAULT_COMMISSION;
        if (slippage < 0) slippage = DEFAULT_SLIPPAGE;
        if (benchmarkCode == null || benchmarkCode.isBlank())
            benchmarkCode = DEFAULT_BENCHMARK;
        if (minCommission < 0) minCommission = DEFAULT_MIN_COMMISSION;
    }

    /** 返回实际佣金：max(金额×费率, 最低佣金) */
    public double calcCommission(double tradeAmount) {
        double fee = tradeAmount * commission;
        return minCommission > 0 ? Math.max(fee, minCommission) : fee;
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("startDate", startDate.toString());
        m.put("endDate", endDate.toString());
        m.put("initialCapital", initialCapital);
        m.put("stampTax", stampTax);
        m.put("commission", commission);
        m.put("slippage", slippage);
        m.put("benchmarkCode", benchmarkCode);
        m.put("minCommission", minCommission);
        return m;
    }
}
