package com.jujin.agent.quant.backtest;

/**
 * 费用模型 — 决定单笔交易的税费成本。
 *
 * <p>回测与实盘共用同一 FeeModel, 从根上对齐交易成本。
 * 不同的市场（A 股 / 港股 / 美股）各自实现不同的费率结构。
 *
 * <p><strong>与滑点正交</strong>：滑点由 {@link SlippageModel} 以价格冲击形式作用在成交价上，
 * FeeModel 只含佣金/印花税/过户费等税费（LEAN ICommissionModel 语义）。
 *
 * @see FillModel 成交模型（决定基础价），SlippageModel 价格冲击，FeeModel 税费成本
 */
@FunctionalInterface
public interface FeeModel {

    /**
     * 计算单笔交易费用。
     *
     * @param tradeAmount 交易金额（买入=投入现金，卖出=卖出所得）
     * @param isBuy       true=买入, false=卖出
     * @return 费用总额（≥0）
     */
    double calc(double tradeAmount, boolean isBuy);

    /**
     * A 股默认费率模型（2024 现行费率）。
     * <ul>
     *   <li>买入：佣金（有最低 5 元兜底）+ 过户费</li>
     *   <li>卖出：印花税 + 佣金（有最低 5 元兜底）+ 过户费</li>
     * </ul>
     *
     * @param commission    佣金率（如 0.00025 = 万分之 2.5）
     * @param stampTax      印花税率（仅卖出，现行 0.0005 = 万分之 5）
     * @param minCommission 单笔最低佣金（A 股 5 元）
     * @param transferFee   过户费率（双向，现行 0.00001 = 十万分之一）
     */
    static FeeModel aShare(double commission, double stampTax, double minCommission, double transferFee) {
        return (amount, isBuy) -> {
            if (amount <= 0) return 0;
            double commFee = Math.max(amount * commission, minCommission);
            double transfer = amount * transferFee;
            double tax = isBuy ? 0 : amount * stampTax;
            double total = commFee + transfer + tax;
            return Math.min(total, amount * 0.5); // 费用上限：交易金额的 50%
        };
    }

    /** 零费用模型 — 用于快速测试或无需摩擦成本的场景。 */
    static FeeModel zero() {
        return (amount, isBuy) -> 0;
    }

    /** 从 BacktestConfig 构造 A 股费用模型（滑点由 SlippageModel 单独处理）。 */
    static FeeModel fromConfig(BacktestConfig config) {
        return aShare(config.commission(), config.stampTax(),
            config.minCommission(), config.transferFee());
    }
}
