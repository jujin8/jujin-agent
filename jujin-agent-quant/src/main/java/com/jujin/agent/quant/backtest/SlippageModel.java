package com.jujin.agent.quant.backtest;

/**
 * 滑点模型 — 决定订单执行价相对市场价的偏移（价格冲击）。
 *
 * <p>与 {@link FeeModel} 正交：FeeModel 决定税费成本，SlippageModel 决定成交价。
 * 成交价 = rawPrice 经滑点调整; 返回 ≤0 表示滑点后价位无效（无法成交）。
 *
 * @see FillModel 成交模型（决定基础价），SlippageModel 在其上加价格冲击
 */
@FunctionalInterface
public interface SlippageModel {

    /**
     * 计算执行价。
     *
     * @param rawPrice 市场价（开盘价/收盘价）
     * @param isBuy    true=买入（抬价）, false=卖出（压价）
     * @return 执行价; ≤0 表示价位无效不可成交
     */
    double adjustPrice(double rawPrice, boolean isBuy);

    /** 恒定比例滑点（如 0.001 = 千分之一）。 */
    static SlippageModel constant(double pct) {
        return (raw, isBuy) -> {
            if (raw <= 0) return -1;
            double adjusted = raw * (isBuy ? 1 + pct : 1 - pct);
            return adjusted > 0 ? adjusted : -1;
        };
    }

    /** 零滑点。 */
    static SlippageModel none() {
        return (raw, isBuy) -> raw > 0 ? raw : -1;
    }

    /** 从 BacktestConfig 构造（无滑点配置 → none）。 */
    static SlippageModel fromConfig(BacktestConfig config) {
        return config.slippage() > 0 ? constant(config.slippage()) : none();
    }
}
