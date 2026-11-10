package com.jujin.agent.quant.risk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.jujin.agent.quant.contract.Position;

/**
 * 组合风险计算 —— **纯函数，无 IO**，所以完全可离线验证。
 *
 * <p>为什么它值得第一个做：持仓只到"有价证券清单"层面，看不到**组合**层面的事实 ——
 * 集中度、行业暴露、相关性、回撤。而这三样恰恰决定"我这 8 只票是不是其实在做同一个赌注"。
 *
 * <p><b>四条口径说明</b>（在这里定死，避免各处重算导致数字不一致）：
 * <table>
 *   <tr><th>指标</th><th>口径</th><th>为什么这么定</th></tr>
 *   <tr><td>权重</td><td>持仓市值 / (持仓市值 + 现金)</td>
 *       <td>用**总资产**而非持仓市值做分母 —— 否则半仓时权重全都虚高一倍</td></tr>
 *   <tr><td>集中度</td><td>top1 / top3 / HHI(Σw²)</td>
 *       <td>HHI 对"两只各 30%"与"六只各 10%"敏感，只看 top1 看不出来</td></tr>
 *   <tr><td>相关性</td><td>日收益率 Pearson，最少 {@link #MIN_RETURNS} 样本</td>
 *       <td>样本太少的相关性不可信 —— **宁可不给，也不给一个看起来精确的噪声**</td></tr>
 *   <tr><td>回撤</td><td>按当前权重固定的历史净值最大回撤</td>
 *       <td>不做动态再平衡（简化已注明）</td></tr>
 * </table>
 */
public final class PortfolioRiskService {

    /** 相关性需要的最少收益率样本（约一个月交易日）。 */
    public static final int MIN_RETURNS = 20;

    /** 单票权重警戒线。 */
    public static final double SINGLE_NAME_WARN = 0.25;

    /** 单行业权重警戒线。 */
    public static final double SECTOR_WARN = 0.40;

    /** 高相关警戒线。 */
    public static final double HIGH_CORR_WARN = 0.80;

    /** 一只持仓的输入。 */
    public record Position(String code, String name, double marketValue, String industry) {}

    /** 风险报告。 */
    public record Report(double totalValue, double positionPct,
                         double top1Weight, double top3Weight, double hhi,
                         List<Map.Entry<String, Double>> weights,
                         List<Map.Entry<String, Double>> sectors,
                         Map<String, Double> correlations,
                         Double maxDrawdown,
                         List<String> warnings) {}

    private PortfolioRiskService() {}

    /** 计算组合风险（不含需要行情序列的指标）。 */
    public static Report analyze(List<Position> positions, double cash) {
        var valid = new ArrayList<Position>();
        double holdings = 0;
        for (var p : positions == null ? List.<Position>of() : positions) {
            if (p == null || p.marketValue() <= 0) continue;
            valid.add(p);
            holdings += p.marketValue();
        }
        double total = holdings + Math.max(cash, 0);
        if (total <= 0) {
            return new Report(0, 0, 0, 0, 0, List.of(), List.of(), Map.of(), null,
                List.of("组合为空（无持仓也无现金）"));
        }

        var weights = new ArrayList<Map.Entry<String, Double>>();
        for (var p : valid) weights.add(Map.entry(p.code(), p.marketValue() / total));
        weights.sort(Map.Entry.<String, Double>comparingByValue().reversed()
            .thenComparing(Map.Entry::getKey));

        double top1 = weights.isEmpty() ? 0 : weights.get(0).getValue();
        double top3 = weights.stream().limit(3).mapToDouble(Map.Entry::getValue).sum();
        double hhi = weights.stream().mapToDouble(e -> e.getValue() * e.getValue()).sum();

        // 行业未知归"未分类"，不丢弃 —— 丢弃会让占比整体偏小
        var sectorMap = new LinkedHashMap<String, Double>();
        for (var p : valid) {
            String ind = p.industry() == null || p.industry().isBlank() ? "未分类" : p.industry();
            sectorMap.merge(ind, p.marketValue() / total, Double::sum);
        }
        var sectors = new ArrayList<>(sectorMap.entrySet());
        sectors.sort(Map.Entry.<String, Double>comparingByValue().reversed()
            .thenComparing(Map.Entry::getKey));

        var warnings = new ArrayList<String>();
        for (var e : weights) {
            if (e.getValue() > SINGLE_NAME_WARN) {
                warnings.add(String.format("单票集中：%s 占 %.1f%%（警戒线 %.0f%%）",
                    e.getKey(), e.getValue() * 100, SINGLE_NAME_WARN * 100));
            }
        }
        for (var e : sectors) {
            if (!"未分类".equals(e.getKey()) && e.getValue() > SECTOR_WARN) {
                warnings.add(String.format("行业集中：%s 占 %.1f%%（警戒线 %.0f%%）",
                    e.getKey(), e.getValue() * 100, SECTOR_WARN * 100));
            }
        }
        // 口径：**八成仓及以上**（>=）才算"仓位重"。用 > 会让恰好 80% 的典型重仓组合漏报。
        if (!weights.isEmpty() && weights.size() <= 3 && holdings / total >= 0.8) {
            warnings.add("持仓数量过少（" + weights.size() + " 只）且仓位重 —— 单一事件即可显著影响净值");
        }

        return new Report(total, Math.max(cash, 0) / total, top1, top3, hhi,
            List.copyOf(weights), List.copyOf(sectors), Map.of(), null, List.copyOf(warnings));
    }

    /** 附上相关性、回撤（数据由调用方喂入）。 */
    public static Report withMarketStats(Report base,
                                         Map<String, List<Double>> priceSeries,
                                         Map<String, Double> weights) {
        if (priceSeries == null || priceSeries.isEmpty()) return base;

        var corr = new LinkedHashMap<String, Double>();
        var codes = new ArrayList<>(priceSeries.keySet());
        for (int i = 0; i < codes.size(); i++) {
            for (int j = i + 1; j < codes.size(); j++) {
                Double r = pearson(returns(priceSeries.get(codes.get(i))),
                    returns(priceSeries.get(codes.get(j))));
                if (r != null) corr.put(codes.get(i) + "~" + codes.get(j), r);
            }
        }
        Double mdd = maxDrawdown(priceSeries, weights);

        var warnings = new ArrayList<>(base.warnings());
        for (var e : corr.entrySet()) {
            if (e.getValue() > HIGH_CORR_WARN) {
                warnings.add(String.format("高相关：%s 日收益相关性 %.2f —— 两只票可能在做同一个赌注",
                    e.getKey(), e.getValue()));
            }
        }
        if (mdd != null && mdd < -0.2) {
            warnings.add(String.format("组合历史最大回撤 %.1f%%（按当前权重近似）", mdd * 100));
        }
        return new Report(base.totalValue(), base.positionPct(), base.top1Weight(),
            base.top3Weight(), base.hhi(), base.weights(), base.sectors(), Map.copyOf(corr),
            mdd, List.copyOf(warnings));
    }

    // ── 统计基元 ────────────────────────────────────────────

    /** 日收益率序列。 */
    public static List<Double> returns(List<Double> prices) {
        var out = new ArrayList<Double>();
        if (prices == null || prices.size() < 2) return out;
        for (int i = 1; i < prices.size(); i++) {
            Double prev = prices.get(i - 1);
            Double cur = prices.get(i);
            if (prev == null || cur == null || prev == 0) continue;
            out.add(cur / prev - 1);
        }
        return out;
    }

    /** Pearson 相关；样本不足或方差为 0 → null（**不给假的 0**）。 */
    public static Double pearson(List<Double> a, List<Double> b) {
        if (a == null || b == null) return null;
        int n = Math.min(a.size(), b.size());
        if (n < MIN_RETURNS) return null;
        double sa = 0, sb = 0;
        for (int i = 0; i < n; i++) {
            sa += a.get(i);
            sb += b.get(i);
        }
        double ma = sa / n, mb = sb / n;
        double cov = 0, va = 0, vb = 0;
        for (int i = 0; i < n; i++) {
            double da = a.get(i) - ma;
            double db = b.get(i) - mb;
            cov += da * db;
            va += da * da;
            vb += db * db;
        }
        if (va == 0 || vb == 0) return null;
        return cov / Math.sqrt(va * vb);
    }

    /** 组合最大回撤（按当前权重固定近似）。返回负值或 null。 */
    public static Double maxDrawdown(Map<String, List<Double>> series, Map<String, Double> weights) {
        if (series == null || series.isEmpty() || weights == null || weights.isEmpty()) return null;
        int len = Integer.MAX_VALUE;
        for (var e : series.entrySet()) {
            if (weights.getOrDefault(e.getKey(), 0.0) <= 0) continue;
            len = Math.min(len, e.getValue() == null ? 0 : e.getValue().size());
        }
        if (len < 2) return null;

        double peak = Double.NEGATIVE_INFINITY;
        double maxDd = 0;
        for (int i = 0; i < len; i++) {
            double nav = 0;
            for (var e : series.entrySet()) {
                double w = weights.getOrDefault(e.getKey(), 0.0);
                if (w <= 0) continue;
                var prices = e.getValue();
                double base = prices.get(0);
                if (base == 0) continue;
                nav += w * (prices.get(i) / base);
            }
            peak = Math.max(peak, nav);
            if (peak > 0) maxDd = Math.min(maxDd, nav / peak - 1);
        }
        return maxDd;
    }

    /** 按权重取前 N 只（编排时的"重点票"候选）。 */
    public static List<String> topCodes(Report report, int n) {
        return report.weights().stream().limit(Math.max(0, n)).map(Map.Entry::getKey).toList();
    }

    /** 排序稳定性辅助（同权重按代码升序，避免 diff 噪声）。 */
    static List<Map.Entry<String, Double>> sortedByWeightThenCode(Map<String, Double> weights) {
        var list = new ArrayList<>(weights.entrySet());
        list.sort(Comparator.<Map.Entry<String, Double>>comparingDouble(Map.Entry::getValue).reversed()
            .thenComparing(Map.Entry::getKey));
        return list;
    }
}
