package com.jujin.agent.data;

import com.jujin.agent.data.db.AdjFactorStore;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 复权因子合并推导 — 东财分红记录（事件全集）× 腾讯 qfq 跳变（事件幅度）。
 *
 * <h3>为什么需要两个源</h3>
 * <ul>
 *   <li><b>东财分红记录</b>：给出全部除权除息事件（含每股派息很小的，
 *       全年累积仍有意义）。但记录的派息金额偶尔与交易所口径不符 —
 *       实测宁德时代 2024-04-30 事件：东财记录"10派20.11元"，而腾讯 K 线
 *       响应里同一事件的元数据是"10派30.17元"，两家前复权序列隐含的调整
 *       幅度也因此差 1.5%。</li>
 *   <li><b>腾讯 qfq/不复权 跳变</b>：由我们 K 线的同一上游源推导，且新浪
 *       在前述争议事件上与腾讯一致（1.0245 vs 1.0237，两vendors 对一家）。
 *       但跳变检测有 1% 阈值，会漏掉小于股价 1% 的小额派息。</li>
 * </ul>
 *
 * <h3>合并规则</h3>
 * <ol>
 *   <li>事件集合取两者并集：东财有记录的事件 + 腾讯检测到跳变的事件；</li>
 *   <li>事件<b>幅度</b>优先取腾讯（跳变区间比值），东财记录只管补腾讯
 *       检测不到的小事件；</li>
 *   <li>同一腾讯跳变区间内若有多个东财事件（如一周内两次除息），区间
 *       倍率只计一次，其余事件倍率记 1.0，避免重复调整。</li>
 * </ol>
 */
public final class AdjFactorBuilder {

    /** 东财事件与腾讯跳变点视为"同一事件"的日期容差（除权日两源可能差几天）。 */
    private static final int EVENT_MATCH_DAYS = 5;

    private AdjFactorBuilder() {}

    /**
     * 合并推导复权变化点。
     *
     * @param dividends  东财分红送转记录（每股口径）
     * @param bars       真实价日 K 线（用于取除权日前收盘价；东财倍率计算用）
     * @param tencentPts 腾讯 qfq/不复权 跳变推出的累计因子点（升序）
     * @return 累计复权因子变化点（升序）；无任何事件时返回空列表
     */
    public static List<AdjFactorStore.FactorPoint> build(
            List<EastMoneyDividendClient.DividendRecord> dividends,
            List<? extends KLineBar> bars,
            List<AdjFactorStore.FactorPoint> tencentPts) {

        Map<LocalDate, Double> closeByDate = new HashMap<>();
        if (bars != null) {
            for (var b : bars) {
                if (b.close() != null && b.close().signum() > 0)
                    closeByDate.put(b.date(), b.close().doubleValue());
            }
        }

        var divs = new ArrayList<EastMoneyDividendClient.DividendRecord>(dividends);
        divs.sort(Comparator.comparing(EastMoneyDividendClient.DividendRecord::exDate));

        var tp = new ArrayList<AdjFactorStore.FactorPoint>(tencentPts);
        tp.sort(Comparator.comparing(AdjFactorStore.FactorPoint::date));

        // 每个腾讯跳变区间的倍率：intervalMult[i] = C_i / C_(i-1)，表示第 i 个点
        // 这一次除权造成的调整幅度。i=0 没有"上一个点"，无法算区间倍率，跳过
        // （该事件只能靠东财记录补，或由区间 i=0→1 覆盖）。
        double[] intervalMult = new double[tp.size()];
        boolean[] intervalUsed = new boolean[tp.size()];
        for (int i = 1; i < tp.size(); i++) {
            double prev = tp.get(i - 1).factor();
            intervalMult[i] = prev > 0 ? tp.get(i).factor() / prev : 1.0;
        }

        // 收集 (日期, 倍率) 贡献
        var contribs = new ArrayList<Contribution>();
        for (var d : divs) {
            int idx = matchTencent(tp, d.exDate());
            if (idx >= 1 && !intervalUsed[idx]) {
                // 该事件落在腾讯可检测区间内 — 用腾讯倍率（权威幅度）
                contribs.add(new Contribution(d.exDate(), intervalMult[idx]));
                intervalUsed[idx] = true;
            } else if (idx >= 1) {
                // 同一区间里的后续事件：倍率已由区间倍率体现，记 1.0 防重复
                contribs.add(new Contribution(d.exDate(), 1.0));
            } else {
                // 腾讯检测不到（小额派息 <1%）— 用东财公式自算
                double mult = derivedMultiplier(d, closeByDate);
                if (mult > 0) contribs.add(new Contribution(d.exDate(), mult));
            }
        }
        // 东财漏记、腾讯却检测到的事件 — 不能丢（否则复权序列断裂）
        for (int i = 1; i < tp.size(); i++) {
            if (intervalUsed[i]) continue;
            LocalDate ptDate = tp.get(i).date();
            boolean hasEmEvent = divs.stream()
                .anyMatch(d -> Math.abs(d.exDate().toEpochDay() - ptDate.toEpochDay()) <= EVENT_MATCH_DAYS);
            if (!hasEmEvent) contribs.add(new Contribution(ptDate, intervalMult[i]));
        }

        // 倍率≈1 的贡献跳过（无实际调整），其余累计乘积
        contribs.sort(Comparator.comparing(Contribution::date));
        var points = new ArrayList<AdjFactorStore.FactorPoint>();
        double cum = 1.0;
        for (var c : contribs) {
            if (!(c.mult() > 1.0005 || c.mult() < 0.9995)) continue;   // 无调整
            cum *= c.mult();
            points.add(new AdjFactorStore.FactorPoint(c.date(), cum));
        }
        return points;
    }

    /** 东财单事件倍率 — 与 {@code AdjFactorStore.buildFromDividends} 同款公式。 */
    private static double derivedMultiplier(EastMoneyDividendClient.DividendRecord d,
                                            Map<LocalDate, Double> closeByDate) {
        double S = d.bonusPerShare() + d.transferPerShare();
        double D = d.dividendPerShare();
        if (S <= 0 && D <= 0) return 0;
        double pre = preClose(closeByDate, d.exDate());
        if (pre <= 0 || pre <= D) return 0;
        return pre * (1 + S) / (pre - D);
    }

    /** 除权日前一交易日收盘价（向前扫 10 个自然日，容忍停牌）。 */
    private static double preClose(Map<LocalDate, Double> closeByDate, LocalDate exDate) {
        LocalDate scan = exDate.minusDays(1);
        for (int i = 0; i < 10 && !scan.isBefore(exDate.minusDays(10)); i++) {
            Double c = closeByDate.get(scan);
            if (c != null && c > 0) return c;
            scan = scan.minusDays(1);
        }
        return 0;
    }

    /** 找与 emDate 配对的腾讯跳变点下标；无配对返回 -1。 */
    private static int matchTencent(List<AdjFactorStore.FactorPoint> tp, LocalDate emDate) {
        for (int i = 0; i < tp.size(); i++) {
            if (Math.abs(tp.get(i).date().toEpochDay() - emDate.toEpochDay()) <= EVENT_MATCH_DAYS) return i;
        }
        return -1;
    }

    private record Contribution(LocalDate date, double mult) {}
}
