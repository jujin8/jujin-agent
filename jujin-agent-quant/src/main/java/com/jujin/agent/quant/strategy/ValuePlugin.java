package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.contract.TradingStrategy;
import com.jujin.agent.quant.contract.ValueStrategyDef;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.jujin.agent.quant.contract.ScoreSlot;
import com.jujin.agent.quant.contract.GateContext;
import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.quant.contract.StrategyPlugin;

/**
 * 价值策略插件 — 逆向+大市值+高股息（百亿龙头，等风来）。
 *
 * <p>专属能力：
 * <ul>
 *   <li>{@link #gate} — 基本面质量闸门（六维交叉验证三层拦截）+ 规模闸门（多份年报全部&gt;100亿，仅 1 份时报&gt;200亿）</li>
 *   <li>{@link #postProcess} — 行业内 PE/PB 标准化（银行 5x 与芯片 50x 不可直接比较）</li>
 * </ul>
 */
public final class ValuePlugin implements StrategyPlugin {

    private final SectorHeatService sectorHeatService;

    @Inject
    public ValuePlugin(SectorHeatService sectorHeatService) {
        this.sectorHeatService = sectorHeatService;
    }

    @Override public String id() { return ValueStrategyDef.ID; }
    @Override public String label() { return ValueStrategyDef.LABEL; }
    @Override public String description() { return ValueStrategyDef.DESCRIPTION; }
    @Override public int suggestedDays() { return ValueStrategyDef.SUGGESTED_DAYS; }
    @Override public String benchmarkCode() { return ValueStrategyDef.BENCHMARK; }
    @Override public Map<Factor, Double> factorWeights() { return ValueStrategyDef.factorWeights(); }
    @Override public ScoreSlot slot() { return ScoreSlot.VALUE; }

    @Override public boolean needsFundamentals() { return true; }

    @Override
    public boolean gate(GateContext ctx) {
        var fundLines = ctx.fundLines();
        if (fundLines == null || fundLines.size() < 2) return true;
        try {
            var quarters = parseQuarterlyData(fundLines);
            if (quarters.size() < 2) return true;
            var latest = quarters.get(quarters.size() - 1);
            if (!checkRoeLayer(quarters, latest)) return false;
            if (!checkProfitDecline(quarters)) return false;
            if (!checkCashQuality(latest)) return false;
            if (!checkLeverage(latest)) return false;
            return scaleGateOk(fundLines);
        } catch (Exception e) {
            return true;
        }
    }

    @Override
    public void postProcess(List<Map.Entry<StockScore, Double>> scored) {
        // 按概念标签分组, 计算每组中位数
        // 先一次性获取所有股票的标签，避免重复调用 getConceptTags
        var codeTags = new java.util.HashMap<String, List<String>>(scored.size());
        Map<String, List<Double>> tagScores = new java.util.HashMap<>();
        for (var e : scored) {
            var code = e.getKey().code();
            var tags = codeTags.get(code);
            if (tags == null) {
                tags = sectorHeatService.getConceptTags(code);
                if (tags.isEmpty()) continue;
                codeTags.put(code, tags);
            }
            String primary = tags.get(0); // 第一个概念标签作为主行业
            tagScores.computeIfAbsent(primary, k -> new ArrayList<>()).add(e.getValue());
        }
        // 组内标准化: 偏离中位数超过15%的部分打折
        for (var e : scored) {
            var code = e.getKey().code();
            var tags = codeTags.get(code);
            if (tags == null || tags.isEmpty()) continue;
            var values = tagScores.get(tags.get(0));
            if (values == null || values.size() < 5) continue;
            values.sort(Double::compareTo);
            double median = values.get(values.size() / 2);
            if (median <= 0) continue;
            double deviation = (e.getValue() - median) / median;
            if (deviation > 0.15) {
                // 偏离行业中位数15%以上的高估值 → 打折
                e.setValue(e.getValue() * (1 - (deviation - 0.15) * 0.5));
            }
        }
    }

    @Override
    public TradingStrategy createStrategy() {
        return new ValueStrategy();
    }

    @Override
    public TradingStrategy createStrategy(StrategyParams.TradeParams trade,
                                          StrategyParams.TimingPolicy timing) {
        return new ValueStrategy(trade, timing);
    }

    // ── 质量闸门（六维交叉验证, 三层拦截，逻辑与评分基座原实现一致）──

    /** 单季度财务快照 — 质量闸门使用。 */
    private record Q(LocalDate d, double profit, double roe,
                     double opcf, double eps, double ta, double te) {}

    private static List<Q> parseQuarterlyData(List<String> lines) {
        var quarters = new ArrayList<Q>();
        for (String line : lines) {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
            String ds = o.getString("reportDate");
            if (ds == null) continue;
            quarters.add(new Q(
                LocalDate.parse(ds.substring(0, 10)),
                dbl(o, "netProfit"), dbl(o, "roe"),
                dbl(o, "opCashFlowPerShare"), dbl(o, "eps"),
                dbl(o, "totalAssets"), dbl(o, "totalEquity")
            ));
        }
        quarters.sort((a, b) -> a.d.compareTo(b.d));
        return quarters;
    }

    /** ROE 检查：最近一期为正，且连续负不超过 1 期。 */
    private static boolean checkRoeLayer(List<Q> quarters, Q latest) {
        if (latest.roe <= 0) return false;
        int negStreak = 0;
        for (int i = quarters.size() - 1; i >= 0; i--) {
            if (quarters.get(i).roe <= 0) negStreak++; else break;
        }
        return negStreak < 2;
    }

    /** 净利润 YoY 检查：同比跌幅 >30% 的次数少于 2 次。 */
    private static boolean checkProfitDecline(List<Q> quarters) {
        int bigDeclines = 0;
        for (int i = quarters.size() - 1; i >= 0; i--) {
            var cur = quarters.get(i);
            int mmdd = cur.d.getMonthValue() * 100 + cur.d.getDayOfMonth();
            for (int j = i - 1; j >= 0; j--) {
                var prev = quarters.get(j);
                if (prev.d.getMonthValue() * 100 + prev.d.getDayOfMonth() == mmdd && prev.profit > 0) {
                    if ((cur.profit - prev.profit) / prev.profit < -0.30) bigDeclines++;
                    break;
                }
            }
        }
        return bigDeclines < 2;
    }

    /** 现金质量检查：经营现金流 / EPS ≥ 0.3。opcf=0 视为缺数据跳过。 */
    private static boolean checkCashQuality(Q latest) {
        if (latest.eps > 0 && latest.opcf != 0) {
            if (latest.opcf / latest.eps < 0.3) return false;
        }
        return true;
    }

    /** 杠杆检查：总资产 / 净资产 ≤ 10 倍。 */
    private static boolean checkLeverage(Q latest) {
        if (latest.ta > 0 && latest.te > 0) {
            if (latest.ta / latest.te > 10) return false;
        }
        return true;
    }

    /** 规模闸门 — 需连续两年营收>50亿，防止一次性暴利小微盘混入。无数据不拦截。 */
    private static boolean scaleGateOk(List<String> fundLines) {
        if (fundLines == null || fundLines.size() < 2) return true;
        try {
            var annualRevs = new ArrayList<Double>();
            for (String line : fundLines) {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                String ds = o.getString("reportDate");
                if (ds == null) continue;
                if (!ds.substring(5, 10).equals("12-31")) continue;
                Double rev = dbl(o, "revenue");
                if (rev != null && rev > 0) annualRevs.add(rev);
            }
            if (annualRevs.isEmpty()) return true;
            // 仅1份年报时门槛提到200亿(防一次性暴利小微盘)
            if (annualRevs.size() == 1) return annualRevs.get(0) >= 20_000_000_000.0;
            // 多份年报:全部必须>100亿
            for (double rev : annualRevs) {
                if (rev < 10_000_000_000.0) return false;
            }
            return true;
        } catch (Exception e) { return true; }
    }

    private static double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return 0;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return 0; }
    }
}