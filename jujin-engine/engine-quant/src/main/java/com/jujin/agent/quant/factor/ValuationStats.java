package com.jujin.agent.quant.factor;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 估值横截面/历史统计的统一口径。
 *
 * <p><b>PE/PB/PS ≤ 0 视为亏损或无意义</b>，不参与中位数、分位与区间 —— 负 PE 会把
 * “便宜”算反。各工具的输入过滤、中位数、历史分位必须走这里，避免每个渲染器各写一份。
 *
 * <p>只做数值计算，不负责格式化：小数位、百分号与“—”的缺失文案由调用方决定。
 */
public final class ValuationStats {

    /** 正样本的最小/最大区间。 */
    public record Range(double min, double max) {}

    private ValuationStats() {}

    /** 过滤 null、非正数与 NaN/Inf，返回不可变正样本。 */
    public static List<Double> positive(List<BigDecimal> values) {
        var out = new ArrayList<Double>();
        if (values == null) return List.of();
        for (var v : values) {
            if (v == null || v.signum() <= 0) continue;
            double d = v.doubleValue();
            if (Double.isFinite(d)) out.add(d);
        }
        return List.copyOf(out);
    }

    /** 中位数；空样本返回 null。 */
    public static Double median(List<Double> values) {
        if (values == null || values.isEmpty()) return null;
        var sorted = new ArrayList<>(values);
        sorted.sort(Double::compareTo);
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2)
            : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    /**
     * {@code latest} 在正样本中的分位（≤ latest 的占比，0..1）。
     *
     * <p>样本为空、latest 为空/非正/非有限时返回 null，由调用方渲染成“—”。
     */
    public static Double percentileRank(List<Double> values, BigDecimal latest) {
        if (values == null || values.isEmpty() || latest == null || latest.signum() <= 0) return null;
        double v = latest.doubleValue();
        if (!Double.isFinite(v)) return null;
        int le = 0;
        for (double x : values) if (x <= v) le++;
        return (double) le / values.size();
    }

    /** 正样本的 min/max；空样本返回 null。 */
    public static Range range(List<Double> values) {
        if (values == null || values.isEmpty()) return null;
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (double v : values) {
            if (!Double.isFinite(v)) continue;
            if (v < min) min = v;
            if (v > max) max = v;
        }
        return min == Double.POSITIVE_INFINITY ? null : new Range(min, max);
    }
}
