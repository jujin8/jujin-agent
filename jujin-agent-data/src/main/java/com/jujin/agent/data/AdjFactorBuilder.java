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

    /**
     * 东财事件与幅度源事件视为"同一事件"的日期容差。必须够宽：同一事件两源的
     * 除权日可能差出好几天（实测茅台"10派3送1"东财记 2006-05-19、新浪记
     * 2006-05-25，差 6 天）；窗口窄于该差会把一个事件计两遍，累计 C 恒高
     * （茅台实测 1.3% 全程偏移）。20 天够覆盖口径差，又远小于两次分红的
     * 正常间隔（中期+年度分红通常隔 2 个月以上）。
     */
    private static final int EVENT_MATCH_DAYS = 20;

    private AdjFactorBuilder() {}

    /**
     * 合并推导复权变化点。
     *
     * @param dividends  东财分红送转记录（每股口径）
     * @param bars       真实价日 K 线（用于取除权日前收盘价；东财倍率计算用）
     * @param magnitudePts 幅度源的累计因子点（升序；新浪 qfq，最新点为 1.0）
     * @return 累计复权因子变化点（升序）；无任何事件时返回空列表
     */
    public static List<AdjFactorStore.FactorPoint> build(
            List<EastMoneyDividendClient.DividendRecord> dividends,
            List<? extends KLineBar> bars,
            List<AdjFactorStore.FactorPoint> magnitudePts) {

        Map<LocalDate, Double> closeByDate = new HashMap<>();
        if (bars != null) {
            for (var b : bars) {
                if (b.close() != null && b.close().signum() > 0)
                    closeByDate.put(b.date(), b.close().doubleValue());
            }
        }

        var divs = new ArrayList<EastMoneyDividendClient.DividendRecord>(dividends);
        divs.sort(Comparator.comparing(EastMoneyDividendClient.DividendRecord::exDate));

        var tp = new ArrayList<AdjFactorStore.FactorPoint>(magnitudePts);
        tp.sort(Comparator.comparing(AdjFactorStore.FactorPoint::date));

        // 每个幅度源事件的倍率。新浪 qfq 因子随时间<b>递减</b>（最新点=1.0），
        // 而标准累计复权因子 C 随时间递增，且 C(t) ∝ 1/f(t)。故第 i 个点造成的
        // 调整幅度 = f(d_(i-1)) / f(d_i)——注意是<b>倒数方向</b>（早期写成
        // f_i/f_(i-1)，方向反了会算出 0.987 这种"负幅度"，累计 C 非单调触发
        // 闸门整体退回东财口径，等于白合并）。
        double[] intervalMult = new double[tp.size()];
        boolean[] intervalUsed = new boolean[tp.size()];
        for (int i = 1; i < tp.size(); i++) {
            double cur = tp.get(i).factor();
            intervalMult[i] = cur > 0 ? tp.get(i - 1).factor() / cur : 1.0;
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
        // 东财漏记、幅度源却有的事件 — 不能丢（否则复权序列断裂）。
        // "附近有东财事件"也要跳过：那种情况东财事件已计过一次，再加一遍就是双计。
        for (int i = 1; i < tp.size(); i++) {
            if (intervalUsed[i]) continue;
            LocalDate ptDate = tp.get(i).date();
            boolean nearEmEvent = divs.stream()
                .anyMatch(d -> Math.abs(d.exDate().toEpochDay() - ptDate.toEpochDay()) <= EVENT_MATCH_DAYS);
            if (!nearEmEvent) contribs.add(new Contribution(ptDate, intervalMult[i]));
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
        // 健全性闸门：合并结果必须满足"累计因子单调不减 + 点数合理"。
        // 腾讯 qfq 的老数据可能是负价格（长年上涨股），比值检测会产出噪声点，
        // 合并后 C 忽上忽下（实测茅台 452 点、非单调）。宁可退回纯东财推导，
        // 也绝不把坏序列写进复权口径——因子错 1%，全部历史回测数字都偏。
        if (!isSane(points)) return eastMoneyOnly(divs, closeByDate);
        return points;
    }

    /** 累计因子必须单调不减，且点数不超过 60（正常 ~1 次/年）。 */
    private static boolean isSane(List<AdjFactorStore.FactorPoint> pts) {
        if (pts.size() > 60) return false;
        for (int i = 1; i < pts.size(); i++) {
            if (pts.get(i).factor() < pts.get(i - 1).factor() * 0.9999) return false;
        }
        return true;
    }

    /** 纯东财分红推导（旧口径）— 合并不可信时的退路。 */
    private static List<AdjFactorStore.FactorPoint> eastMoneyOnly(
            List<EastMoneyDividendClient.DividendRecord> divs,
            Map<LocalDate, Double> closeByDate) {
        var sorted = new ArrayList<EastMoneyDividendClient.DividendRecord>(divs);
        sorted.sort(Comparator.comparing(EastMoneyDividendClient.DividendRecord::exDate));
        var points = new ArrayList<AdjFactorStore.FactorPoint>();
        double cum = 1.0;
        for (var d : sorted) {
            double mult = derivedMultiplier(d, closeByDate);
            if (mult <= 0) continue;
            cum *= mult;
            points.add(new AdjFactorStore.FactorPoint(d.exDate(), cum));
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
