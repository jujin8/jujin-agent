package com.jujin.agent.quant.factor;

import com.jujin.agent.data.db.ConsensusCache;
import com.jujin.agent.data.db.MarginCache;
import com.jujin.agent.data.db.ValuationCache;
import com.jujin.agent.quant.factor.FactorEngine.Fund;
import com.jujin.agent.quant.factor.FactorEngine.FundLine;
import com.jujin.agent.quant.factor.FactorMath.WindowStats;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.jujin.agent.quant.factor.FactorMath.*;

/**
 * 一次 {@code computeWithData} 的只读上下文 —— 每个 {@link FactorCalc} 的入参。
 *
 * <p>把 {@link FactorDataLoader.Window} 的原始窗口输入交给因子公式，同时把
 * <b>多个因子共享的派生子计算</b>（最新基本面快照、TTM EPS、同比增速、深层质量、
 * 一致预期、估值分位、艾古结构）记忆化：公式仍写在各自的枚举声明里，
 * 但同一天不会为每个因子重复扫描同一份财报/缓存。
 *
 * <p>不是线程安全的：一个实例只在单日单线程计算内使用。
 */
final class FactorContext {

    private final WindowStats stats;
    private final double[] close, high, low, volume;
    private final long[] days;
    private final double rawClose;
    private final List<FundLine> funds;
    private final List<ConsensusCache.Snapshot> consensus;
    private final List<MarginCache.MarginRecord> margin;
    private final List<ValuationCache.ValuationRecord> valuation;
    private final LocalDate asOf;
    private final FactorDataLoader data;
    /** 已产出的因子值（按枚举声明顺序写入），供跨因子依赖读取（如 TRUE_PROFIT）。 */
    private final Map<Factor, Double> values;

    FactorContext(FactorDataLoader.Window w, LocalDate asOf, FactorDataLoader data,
                  Map<Factor, Double> values) {
        this.stats = w.stats();
        this.close = w.close();
        this.high = w.high();
        this.low = w.low();
        this.volume = w.volume();
        this.days = w.days();
        this.rawClose = w.rawClose();
        this.funds = w.funds();
        this.consensus = w.consensus();
        this.margin = w.margin();
        this.valuation = w.valuation();
        this.asOf = asOf;
        this.data = data;
        this.values = values;
    }

    // ═══════════════════════════════════════════════════
    // 原始输入
    // ═══════════════════════════════════════════════════

    WindowStats stats() { return stats; }
    double[] close() { return close; }
    double[] high() { return high; }
    double[] low() { return low; }
    double[] volume() { return volume; }
    long[] days() { return days; }
    double rawClose() { return rawClose; }
    List<FundLine> funds() { return funds; }
    List<ConsensusCache.Snapshot> consensus() { return consensus; }
    List<MarginCache.MarginRecord> margin() { return margin; }
    List<ValuationCache.ValuationRecord> valuation() { return valuation; }
    LocalDate asOf() { return asOf; }

    /** K 线根数；无 K 线时为 0。 */
    int n() { return stats == null ? 0 : stats.n; }

    /** 该日是否有一根有效 K 线 —— 原 {@code if (s != null && s.close > 0)} 的显式化。 */
    boolean klineOk() { return stats != null && stats.close > 0; }

    /**
     * 估值用价格：真实价优先，缺失回退前复权（与旧实现一致）。
     * 只能在 {@link #klineOk()} 为真时调用。
     */
    double price() { return rawClose > 0 ? rawClose : stats.close; }

    /** 已产出的因子值（跨因子依赖用）。 */
    boolean has(Factor f) { return values.containsKey(f); }
    Double value(Factor f) { return values.get(f); }

    // ═══════════════════════════════════════════════════
    // 基本面派生（记忆化）
    // ═══════════════════════════════════════════════════

    /** 最新一期基本面行；无财报时 null。 */
    FundLine latestLine() {
        return funds == null || funds.isEmpty() ? null : funds.get(funds.size() - 1);
    }

    Fund latestFund() {
        FundLine l = latestLine();
        return l == null ? null : l.fund();
    }

    /** 负净资产闸门：资不抵债则盈利/估值因子归零。 */
    boolean insolvent() {
        Fund f = latestFund();
        return f != null && f.totalEquity() != null && f.totalEquity() <= 0;
    }

    private boolean ttmEpsDone;
    private Double ttmEps;
    /** TTM EPS（复用 ValuationScoreUtil 数值算法）；无数据时 null。 */
    Double ttmEps() {
        if (!ttmEpsDone) {
            ttmEps = ttmEpsFromFundLines(funds);
            ttmEpsDone = true;
        }
        return ttmEps;
    }

    private boolean annualRevenueDone;
    private Double annualRevenue;
    /** 最新一期营收年化；无数据时 null。 */
    Double annualRevenue() {
        if (!annualRevenueDone) {
            FundLine line = latestLine();
            Fund f = line == null ? null : line.fund();
            annualRevenue = f != null && f.revenue() != null && f.revenue() > 0
                ? annualizeCumulative(line.reportDate(), f.revenue()) : null;
            annualRevenueDone = true;
        }
        return annualRevenue;
    }

    private boolean growthDone;
    private Growth growth;

    /** 增速三项（EPS 同比 / 增速加速度 / 营收同比）；不适用项为 null。 */
    record Growth(Double eps, Double accel, Double rev) {}

    Growth growth() {
        if (!growthDone) {
            growth = computeGrowth(funds);
            growthDone = true;
        }
        return growth;
    }

    /** 与旧 {@code computeGrowth} 逐行同构：匹配同季 (mm-dd) 做 YoY。 */
    private static Growth computeGrowth(List<FundLine> sorted) {
        if (sorted == null || sorted.size() < 2) return new Growth(null, null, null);

        FundLine latest = sorted.get(sorted.size() - 1);
        String mmdd = latest.reportDate().toString().substring(5, 10);
        String year = latest.reportDate().toString().substring(0, 4);
        Fund latestFund = latest.fund();
        if (latestFund == null) return new Growth(null, null, null);

        for (int i = sorted.size() - 2; i >= 0; i--) {
            FundLine cand = sorted.get(i);
            String cMmdd = cand.reportDate().toString().substring(5, 10);
            String cYear = cand.reportDate().toString().substring(0, 4);
            if (cMmdd.equals(mmdd) && !cYear.equals(year)) {
                Fund yearAgo = cand.fund();
                if (yearAgo == null) break;
                Double eps = null, accel = null, rev = null;
                if (latestFund.eps() != null && yearAgo.eps() != null && yearAgo.eps() > 0) {
                    double growth = (latestFund.eps() - yearAgo.eps()) / yearAgo.eps();
                    eps = pctIntensity(growth * 100, 50);
                    // 增速加速度(环比改善): 最新期YoY − 上期(去年)YoY — 捕获增速反转
                    // (药明康德 2024Q1 -11% → 2025Q1 +89%: 静态增速低分但改善+100pp → 高分)
                    for (int j = i - 1; j >= 0; j--) {
                        FundLine cand2 = sorted.get(j);
                        if (cand2.reportDate().toString().substring(5, 10).equals(cMmdd)
                            && !cand2.reportDate().toString().substring(0, 4).equals(cYear)) {
                            Fund twoYearsAgo = cand2.fund();
                            if (twoYearsAgo != null && twoYearsAgo.eps() != null && twoYearsAgo.eps() > 0) {
                                double prevGrowth = (yearAgo.eps() - twoYearsAgo.eps()) / twoYearsAgo.eps();
                                double accelPp = (growth - prevGrowth) * 100;  // 百分点
                                accel = pctIntensity(accelPp, 100);
                            }
                            break;
                        }
                    }
                } else {
                    // 回退: 同源 netProfitYoy（原 SECTOR_EARNINGS 数据源，已预解析到 Fund），
                    // 保证 SECTOR_EARNINGS→EPS_GROWTH 合并后覆盖率一致（~98%）
                    if (latestFund.netProfitYoy() != null) {
                        eps = pctIntensity(Math.max(latestFund.netProfitYoy(), 0), 50);
                    }
                }
                if (latestFund.revenue() != null && yearAgo.revenue() != null && yearAgo.revenue() > 0) {
                    double revGrowth = (latestFund.revenue() - yearAgo.revenue()) / yearAgo.revenue();
                    rev = pctIntensity(revGrowth * 100, 50);
                }
                return new Growth(eps, accel, rev);
            }
        }
        return new Growth(null, null, null);
    }

    private boolean stabilityDone;
    private Double stability;

    /** 盈利稳定性（ROE 标准差归一到 0-100）；样本 <3 时 null。 */
    Double stability() {
        if (!stabilityDone) {
            stability = computeStability(funds);
            stabilityDone = true;
        }
        return stability;
    }

    private static Double computeStability(List<FundLine> sorted) {
        var roes = new ArrayList<Double>();
        for (var e : sorted) {
            Fund fu = e.fund();
            if (fu != null && fu.roe() != null) roes.add(annualizeRoe(e.reportDate(), fu.roe()));
        }
        if (roes.size() < 3) return null;
        double mean = roes.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double var = roes.stream().mapToDouble(r -> (r - mean) * (r - mean)).average().orElse(0);
        double std = Math.sqrt(var);
        return clamp((20 - std) / 20 * 100);
    }

    private boolean deepQualityDone;
    private DeepQuality deepQuality;

    /** 深度质量的原始解析结果；字段缺失为 null。 */
    record DeepQuality(Double assetTurnover, Double cashQuality) {}

    /** 现金质量 / 资产周转率（依赖 balance sheet + cash flow，仅最新一期）。 */
    DeepQuality deepQuality() {
        if (!deepQualityDone) {
            deepQuality = computeDeepQuality();
            deepQualityDone = true;
        }
        return deepQuality;
    }

    private DeepQuality computeDeepQuality() {
        FundLine line = latestLine();
        Fund latest = line == null ? null : line.fund();
        if (latest == null) return new DeepQuality(null, null);
        Double revenue = annualRevenue();
        try {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line.rawJson());
            // 总资产 / 每股经营现金流
            Double ta = dbl(o, "totalAssets");
            Double ocfs = dbl(o, "opCashFlowPerShare");

            // Asset turnover = revenue / totalAssets
            Double turnover = null;
            if (ta != null && ta > 0 && revenue != null && revenue > 0) {
                double t = revenue / ta;
                turnover = clamp(t / 3.0 * 100);
            }
            // Cash quality = opCashFlowPerShare / eps
            Double cash = null;
            if (ocfs != null && latest.eps() != null && latest.eps() > 0) {
                double cq = ocfs / latest.eps();
                // 带宽 [0,2]（原 cq×100 无上限，实测 60-80% 双峰饱和在 0/100）
                cash = clamp(cq / 2.0 * 100);
            }
            return new DeepQuality(turnover, cash);
        } catch (Exception ignored) {
            return new DeepQuality(null, null);
        }
    }

    // ═══════════════════════════════════════════════════
    // 一致预期 / 两融（记忆化）
    // ═══════════════════════════════════════════════════

    /** 一致预期两项；整个一致预期不可用时 null（此时两融因子也不产出，与旧实现一致）。 */
    record ConsensusView(Double expectPeg, Double expectRevision) {}

    private boolean consensusDone;
    private ConsensusView consensusView;

    ConsensusView consensusView() {
        if (!consensusDone) {
            consensusView = computeConsensusView();
            consensusDone = true;
        }
        return consensusView;
    }

    private ConsensusView computeConsensusView() {
        if (consensus == null || consensus.isEmpty() || price() <= 0) return null;

        // 最新采集日（≤ asOf；回测逐日调用时列表含未来快照，必须按日过滤，否则前视）
        ConsensusCache.Snapshot latest = null;
        for (var s : consensus) {
            if (!s.date().isAfter(asOf)) latest = s;
        }
        if (latest == null) return null;

        // ① EXPECT_PEG：最近两个财年的预期 EPS 增速 + 次年预期 PE
        //    取财年最小的两年（最近可得），EPS 升序（querySnapshots 已按财年升序）
        var eps = latest.records().stream()
            .filter(r -> r.eps() != null && r.eps() > 0)
            .sorted(java.util.Comparator.comparing(ConsensusCache.ConsensusRecord::fiscalYear))
            .toList();
        Double expectPeg = null;
        if (eps.size() >= 2) {
            double g = (eps.get(1).eps() - eps.get(0).eps()) / eps.get(0).eps() * 100;  // 明年 vs 今年
            if (g > 0) {
                double fwdPe = price() / eps.get(1).eps();
                double peg = fwdPe / g;
                // 与 Factor.PEG 同口径（越高=越贵），符号由策略权重决定
                expectPeg = clamp(peg / 3.0 * 100);
            }
        }

        // ② EXPECT_REVISION：同财年 EPS 预测 vs ~20 日前的变化率（财年对齐，避免跨年比较）
        Double expectRevision = null;
        var refDate = latest.date().minusDays(20);
        ConsensusCache.Snapshot pastSnap = null;
        for (var s : consensus) {
            if (!s.date().isAfter(refDate)) pastSnap = s;
        }
        if (pastSnap != null && !eps.isEmpty()) {
            var pastByFy = new HashMap<String, Double>();
            for (var r : pastSnap.records()) {
                if (r.eps() != null && r.eps() > 0) pastByFy.put(r.fiscalYear(), r.eps());
            }
            for (var nowRec : eps) {
                Double pastEps = pastByFy.get(nowRec.fiscalYear());
                if (pastEps != null && pastEps > 0) {
                    double rev = (nowRec.eps() - pastEps) / pastEps * 100;   // %
                    expectRevision = clamp((rev + 5) / 10 * 100);  // ±5% → 0/100
                    break;
                }
            }
        }
        return new ConsensusView(expectPeg, expectRevision);
    }

    private boolean marginLatestDone;
    private MarginCache.MarginRecord marginLatest;

    /** ≤ asOf 的最新一条两融记录；无数据时 null。 */
    MarginCache.MarginRecord marginLatest() {
        if (!marginLatestDone) {
            marginLatest = margin == null || margin.isEmpty() ? null
                : margin.stream()
                    .filter(m -> !m.date().isAfter(asOf))
                    .reduce((a, b) -> b)
                    .orElse(null);
            marginLatestDone = true;
        }
        return marginLatest;
    }

    // ═══════════════════════════════════════════════════
    // 估值历史分位（记忆化）
    // ═══════════════════════════════════════════════════

    private boolean valuationPctlDone;
    private Double valuationPctl;

    /** PE-TTM 自身历史分位（0-100）；样本不足 120 时 null。 */
    Double valuationPercentile() {
        if (!valuationPctlDone) {
            valuationPctl = computeValuationPercentile();
            valuationPctlDone = true;
        }
        return valuationPctl;
    }

    private Double computeValuationPercentile() {
        if (valuation == null || valuation.size() < 120) return null;
        var pes = new ArrayList<Double>(valuation.size());
        for (var r : valuation) {
            if (r.peTtm() != null) {
                double v = r.peTtm().doubleValue();
                if (v > 0) pes.add(v);   // 亏损股 PE 为负/空，剔除
            }
        }
        if (pes.size() < 120) return null;
        double cur = pes.get(pes.size() - 1);   // 序列按日期升序，末位=最新（≤ asOf）
        int below = 0;
        for (double v : pes) if (v <= cur) below++;
        return clamp((double) below / pes.size() * 100);
    }

    // ═══════════════════════════════════════════════════
    // 艾古形态（记忆化）
    // ═══════════════════════════════════════════════════

    private boolean aiguStructureDone;
    private AiguPatternMetrics.Structure aiguStructure;

    AiguPatternMetrics.Structure aiguStructure() {
        if (!aiguStructureDone) {
            aiguStructure = AiguPatternMetrics.structure(close, high, low, volume, stats.n);
            aiguStructureDone = true;
        }
        return aiguStructure;
    }

    private boolean aiguPullbackDone;
    private AiguPatternMetrics.Pullback aiguPullback;

    AiguPatternMetrics.Pullback aiguPullback() {
        if (!aiguPullbackDone) {
            aiguPullback = AiguPatternMetrics.pullback(close, volume, stats.n);
            aiguPullbackDone = true;
        }
        return aiguPullback;
    }

    // ═══════════════════════════════════════════════════
    // 基准指数（取数在 loader，内部已按交易日缓存）
    // ═══════════════════════════════════════════════════

    /** 基准指数截至 asOf 的 120 日收益。 */
    double benchmarkMomentum() {
        return data.benchmarkMomentum(asOf);
    }

    /** 牛市放宽系数：基准 120 日动量 >15% → 0，否则 1.0。 */
    double bullRelax() {
        return benchmarkMomentum() > 0.15 ? 0.0 : 1.0;
    }

    /** 基准指数日收益表（ANOMALY 逆常性对齐用）。 */
    Map<LocalDate, Double> benchmarkDailyReturns() {
        return data.benchmarkDailyReturns(asOf);
    }
}
