package com.jujin.agent.quant.backtest;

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
    double   stampTax,           // 印花税（仅卖出）
    double   commission,         // 佣金率
    double   slippage,           // 滑点
    String   benchmarkCode,      // 基准代码
    double   minCommission,      // 单笔最低佣金（A 股 5 元，0=无下限）
    double   transferFee,        // 过户费（沪深统一，双向）
    /** 参数覆盖（形态还原门控阈值等）— 逐次回测可传，落在结果 JSON 里可复现。 */
    Map<String, Double> overrides
) {
    /** 兼容构造（无覆盖）。 */
    public BacktestConfig(LocalDate startDate, LocalDate endDate, double initialCapital,
                          double stampTax, double commission, double slippage,
                          String benchmarkCode, double minCommission, double transferFee) {
        this(startDate, endDate, initialCapital, stampTax, commission, slippage,
            benchmarkCode, minCommission, transferFee, Map.of());
    }
    /** 现行费率（2023-08-28 起）：印花税 0.05% 仅卖出。 */
    public static final double DEFAULT_STAMP_TAX = 0.0005;
    public static final double DEFAULT_COMMISSION = 0.00025;
    public static final double DEFAULT_SLIPPAGE = 0.001;
    public static final String DEFAULT_BENCHMARK = "000905"; // 中证500
    public static final double DEFAULT_MIN_COMMISSION = 5.0; // A 股最低 5 元
    /** 过户费 0.001%（十万分之一），2022-04-29 起沪深统一。 */
    public static final double DEFAULT_TRANSFER_FEE = 0.00001;

    public static BacktestConfig standard(LocalDate startDate, LocalDate endDate) {
        return new BacktestConfig(startDate, endDate, 1.0,
            DEFAULT_STAMP_TAX, DEFAULT_COMMISSION, DEFAULT_SLIPPAGE,
            DEFAULT_BENCHMARK, DEFAULT_MIN_COMMISSION, DEFAULT_TRANSFER_FEE);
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
        if (transferFee < 0) transferFee = DEFAULT_TRANSFER_FEE;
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
        m.put("transferFee", transferFee);
        if (overrides != null && !overrides.isEmpty()) {
            m.put("overrides", new LinkedHashMap<>(overrides));
        }
        return m;
    }
}
