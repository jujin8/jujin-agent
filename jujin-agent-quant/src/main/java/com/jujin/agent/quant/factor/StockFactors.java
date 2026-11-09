package com.jujin.agent.quant.factor;

import java.util.EnumMap;
import java.util.Map;

/**
 * 一只股票在某时点的客观因子强度集合(0-100, 中性 50)。
 *
 * <p>由 {@link FactorEngine} 一次性算出自本地缓存,三种哲学共享同一份,
 * 各自用带符号权重读取。
 *
 * <h3>缺失因子约定</h3>
 * 因子可能因基础数据不足而未计算（如 ROADMAP 需要 250+ 根 K 线，
 * 刚上市股票不满足）。未计算的因子<strong>不会出现在 map 中</strong>
 * （H2 的 factors_json 里没有该 key），序列化回来后需用 {@link #has(Factor)}
 * 判断存在性，不要依赖 {@link #get(Factor)} 返回 50 来推断"有数据"。
 * <pre>{@code
 *   // ✅ 正确
 *   if (factors.has(Factor.HORIZON_DIST)) {
 *       double horizon = factors.get(Factor.HORIZON_DIST);
 *       score += weight * (horizon - 50);
 *   }
 *
 *   // ❌ 错误：get 返回 NEUTRAL(50) 无法区分"有值=50"和"没算"
 *   double horizon = factors.get(Factor.HORIZON_DIST);
 *   score += weight * (horizon - 50);  // 没算时也参与了
 * }</pre>
 */
public final class StockFactors {

    private final Map<Factor, Double> intensities;

    public StockFactors(Map<Factor, Double> intensities) {
        this.intensities = intensities;
    }

    /**
     * 因子强度;无数据返回中性 50。
     *
     * <p>注意：返回 50 不代表因子被算出来且恰好为 50，
     * 也可能是该因子因数据不足未计算。如需区分请用 {@link #has(Factor)}。
     */
    public double get(Factor f) {
        Double v = intensities.get(f);
        return v != null ? v : Factor.NEUTRAL;
    }

    /** 该因子是否有真实计算值（而非缺省填充）。 */
    public boolean has(Factor f) {
        return intensities.containsKey(f);
    }

    /**
     * 按策略权重读取并算分(0-100, 裁剪)。
     * 权重可正可负:正=该因子强度越高越加分,负=越高越减分。
     * 缺数据因子按中性 50 参与(不惩罚也无加成)。
     *
     * <p>以 50 为中心做增量: {@code 50 + Σ wᵢ·(fᵢ−50) / Σ|wᵢ|}。
     * 中性数据(fᵢ=50)不产生偏差,确保正负权重不平衡时基准仍为 50。
     */
    public double score(Map<Factor, Double> weights) {
        double sum = 0, wsum = 0;
        for (var e : weights.entrySet()) {
            double w = e.getValue();
            if (w == 0) continue;
            // 以 50 为中心: 因子偏离中性多少,权重决定加分/扣分
            sum += w * (get(e.getKey()) - Factor.NEUTRAL);
            wsum += Math.abs(w);
        }
        if (wsum == 0) return Factor.NEUTRAL;
        return clamp(Factor.NEUTRAL + sum / wsum);
    }

    private static double clamp(double v) {
        return Math.max(0, Math.min(100, v));
    }

    /** 有多少个因子有真实数据（非缺省填充）。 */
    public int available() { return intensities.size(); }

    /** 便捷构造。 */
    public static StockFactors of(Map<Factor, Double> intensities) {
        return new StockFactors(new EnumMap<>(intensities));
    }
}
