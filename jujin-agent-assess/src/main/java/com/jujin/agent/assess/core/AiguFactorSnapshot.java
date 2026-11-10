package com.jujin.agent.assess.core;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.data.indicator.TechnicalSummary;
import com.jujin.freeway.flow.FlowContext;

import java.util.List;

/**
 * 艾古量化因子快照 — 确定性数值化计算（零 LLM、零网络）。
 *
 * <p>把"艾古理论"的观察维度数值化：量价背离、反者道之动（52周位置）、
 * 路线图阶段、庄影量能结构、趋势结构、波动位置、区间结构、MACD 动能。
 * 全部由 K 线 + {@link TechnicalSummary} 推导，同一输入恒同输出。
 *
 * <p>由 collect 节点（{@link DataAssembler}）预计算后写入 {@code KEY.AIGU_FACTOR_DATA}，
 * 观察员（Observer）直接消费；图外调用经 {@link #computeFrom(FlowContext)} 兜底。
 */
public final class AiguFactorSnapshot {

    private AiguFactorSnapshot() {}

    /** 从 FlowContext 提取 bars/technical_summary 计算 — Observer 兜底与外部调用共用。 */
    public static String computeFrom(FlowContext ctx) {
        var bars = ctx.<List<KLineBar>>getAs(KEY.BARS);
        var ts = ctx.<TechnicalSummary>getAs(KEY.TECHNICAL_SUMMARY);
        return compute(bars, ts);
    }

    /** 计算艾古数值因子快照。数据不足（bars &lt; 20 或 ts 缺失）返回 null。 */
    public static String compute(List<? extends KLineBar> bars, TechnicalSummary ts) {
        if (bars == null || bars.size() < 20) return null;
        if (ts == null) return null;
        var sb = new StringBuilder();
        int n = bars.size();
        double close = ts.latestClose().doubleValue();

        // ── 1. 量价背离: 价格 vs 成交量趋势 ──
        double pNow = bars.get(n - 1).close().doubleValue();
        double p20 = bars.get(n - 20).close().doubleValue();
        double pChg = p20 > 0 ? (pNow - p20) / p20 * 100 : 0;
        long vol5 = 0, vol20 = 0;
        for (int i = n - 5; i < n; i++) vol5 += bars.get(i).volume();
        for (int i = n - 20; i < n; i++) vol20 += bars.get(i).volume();
        double vRatio = vol20 > 0 ? (vol5 / 5.0) / (vol20 / 20.0) : 1;
        sb.append(String.format("量价背离: 20日涨%.1f%% | 量比(5/20)%.2fx", pChg, vRatio));
        String tsDiv = ts.volDivergence();
        if (tsDiv != null && !"无背离".equals(tsDiv)) sb.append(" | 短窗: ").append(tsDiv);
        if (pChg > 5 && vRatio < 0.8) sb.append(" → 价涨量缩=衰竭\n");
        else if (pChg < -5 && vRatio > 1.2) sb.append(" → 价跌量增=吸筹\n");
        else sb.append(" → 价量同向\n");

        // ── 2. 反者道之动: 52周位置 + 距高点回撤 ──
        if (ts.high52w().signum() > 0 && ts.low52w().signum() > 0) {
            double hi52 = ts.high52w().doubleValue();
            double lo52 = ts.low52w().doubleValue();
            double pos52w = hi52 > lo52 ? (close - lo52) / (hi52 - lo52) * 100 : 50;
            double drawdown = (close - hi52) / hi52 * 100;
            sb.append(String.format("反者道之动: 52周位置%.0f%% | 距高点%.1f%%", pos52w, drawdown));
            if (pos52w > 85) sb.append(" → 高位-趋势确认即反转风险\n");
            else if (pos52w < 15) sb.append(" → 低位-绝望中见底\n");
            else sb.append(" → 中性区间\n");
        }

        // ── 3. 路线图阶段: 52周+60日联合判断 ──
        double hi60 = ts.high60d().doubleValue();
        double lo60 = ts.low60d().doubleValue();
        double chg60 = hi60 > lo60 ? (close - lo60) / (hi60 - lo60) * 100 : 50;
        double pos52w = ts.high52w().signum() > 0 && ts.low52w().signum() > 0
            && ts.high52w().doubleValue() > ts.low52w().doubleValue()
            ? (close - ts.low52w().doubleValue())
                / (ts.high52w().doubleValue() - ts.low52w().doubleValue()) * 100 : 50;
        sb.append(String.format("路线图: 60日%.0f%% 52周%.0f%%", chg60, pos52w));
        if (pos52w < 30 && chg60 < 40) sb.append(" → 底部吸筹/洗盘\n");
        else if (pos52w > 70 && chg60 > 60) sb.append(" → 主升/出货\n");
        else sb.append(" → 震荡过渡\n");

        // ── 4. 庄影量能结构: 5日/60日均量趋势 + 最新量比 ──
        long vol60 = 0;
        for (int i = Math.max(0, n - 60); i < n; i++) vol60 += bars.get(i).volume();
        double volTrend = vol60 > 0 ? (vol5 / 5.0) / (vol60 / Math.min(60, n)) : 1;
        double latestRatio = ts.volRatio().doubleValue();
        sb.append(String.format("庄影量能: 量能趋势%.2fx(5日/60日) | 最新量比%.2fx", volTrend, latestRatio));
        if (volTrend > 1.5 && latestRatio > 2) sb.append(" → 明显放量(庄影显形)\n");
        else if (volTrend < 0.6) sb.append(" → 持续缩量(无庄/观望)\n");
        else sb.append(" → 量能平稳\n");

        // ── 5. 趋势结构: MA 排列 + 乖离 ──
        double ma20 = ts.ma20().doubleValue();
        double bias = ma20 > 0 ? (close - ma20) / ma20 * 100 : 0;
        sb.append(String.format("趋势结构: %s | 乖离(收/MA20)%.1f%%\n", ts.maAlignment(), bias));

        // ── 6. 波动位置: 布林带 + RSI ──
        sb.append(String.format("波动位置: %s | RSI%.0f(%s)\n",
            ts.bollPosition(), ts.rsi14().doubleValue(), ts.rsiZone()));

        // ── 7. 区间结构: 距支撑/阻力 ──
        double sup = ts.support().doubleValue();
        double res = ts.resistance().doubleValue();
        double supDist = sup > 0 ? (close - sup) / sup * 100 : 0;
        double resDist = res > 0 ? (res - close) / res * 100 : 0;
        sb.append(String.format("区间结构: 距支撑%.1f%% 距阻力%.1f%%\n", supDist, resDist));

        // ── 8. 动能: MACD ──
        sb.append(String.format("动能: MACD %s | 柱%.3f\n", ts.macdSignal(), ts.macdHist().doubleValue()));

        return sb.toString();
    }
}