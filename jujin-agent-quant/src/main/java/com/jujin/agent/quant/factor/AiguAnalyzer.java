package com.jujin.agent.quant.factor;

import com.jujin.agent.storage.KLineBar;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;

/**
 * 艾古量价框架的纯计算入口（Layer 0 + Layer 1）。
 *
 * <p>只回答"结构是什么、触发了哪些信号"，不做组合/仓位/回测。所有输入都是
 * 已排序的日线数组（最后一项 = asOf），不访问数据库、不发网络请求，因而可以
 * 在诊断、选股、回测候选股过滤中复用。
 *
 * <h3>当前边界</h3>
 * <ul>
 *   <li>R1–R8 已按原文校正：R1 持续 K 根；R2 实体≥0.7、V≥MA×2、收盘≥前阴开盘；
 *       R3 大幅低开高走中阳；R4 左右底时间/量能不对称；R5 斜率/量能递减；
 *       R7 反复放量上攻后缩量上涨。</li>
 *   <li>{@link AiguRuleEngine} 只把信号翻译成 BUY/AVOID/WATCH/NONE 决策，
 *       <b>尚未接入选股或现有 AiguStrategy 的交易行为</b>。</li>
 *   <li>获利盘/供给地图是成交量衰减近似，不是真实筹码分布；调用方必须固定价格口径。</li>
 *   <li>没有历史分钟线：R6 与“分时一票否决”用日线代理，置信度不能当成分钟级证据；
 *       R4 头肩底暂未实现，双底优先。</li>
 * </ul>
 */
public final class AiguAnalyzer {

    /** 完整分析的最小 K 线数；次新股 R6 走独立短路，不受此限制。 */
    private static final int MIN_BARS = 60;
    private static final int RSI_PERIOD = 14;
    private static final int ATR_PERIOD = 14;
    private static final int SUPPLY_LOOKBACK = 250;
    private static final double SUPPLY_HALF_LIFE = 60.0;
    private static final double WAVE_PIVOT_PCT = 0.04;
    /** R2 原文：实体 >0.7、V_t > MA×2、收盘 ≥ 前阴开盘。 */
    private static final double R2_BODY_MIN = 0.70;
    private static final double R2_VOLUME_MULT = 2.0;
    /** R3 原文：大幅低开高走中阳 + 放量。 */
    private static final double R3_GAP_DOWN = 0.03;
    private static final double R3_BODY_MIN = 0.50;
    private static final double R3_VOLUME_MULT = 1.5;
    /** R7 原文：反复放量上攻后缩量上涨。 */
    private static final int R7_ATTACK_LOOKBACK = 10;
    private static final double R7_ATTACK_VOLUME = 1.5;
    private static final double R7_SHRINK_RATIO = 0.90;

    private AiguAnalyzer() {}

    public static AiguAssessment analyze(List<KLineBar> bars, int listedTradingDays) {
        return analyze(bars, listedTradingDays, AiguTuning.DEFAULT);
    }

    public static AiguAssessment analyze(List<KLineBar> bars, int listedTradingDays,
                                         AiguTuning tuning) {
        if (bars == null || bars.isEmpty()) {
            return AiguAssessment.empty(bars == null ? 0 : bars.size(),
                "K 线不足，无法做艾古结构诊断");
        }
        int n = bars.size();
        double[] open = new double[n];
        double[] high = new double[n];
        double[] low = new double[n];
        double[] close = new double[n];
        double[] volume = new double[n];
        for (int i = 0; i < n; i++) {
            var b = bars.get(i);
            open[i] = b.open().doubleValue();
            high[i] = b.high().doubleValue();
            low[i] = b.low().doubleValue();
            close[i] = b.close().doubleValue();
            volume[i] = b.volume();
        }
        return analyze(open, high, low, close, volume, listedTradingDays, tuning);
    }

    /**
     * @param listedTradingDays 距上市交易日数；未知传 -1（R6 不激活）
     */
    public static AiguAssessment analyze(double[] open, double[] high, double[] low,
                                         double[] close, double[] volume,
                                         int listedTradingDays) {
        return analyze(open, high, low, close, volume, listedTradingDays,
            AiguTuning.DEFAULT);
    }

    public static AiguAssessment analyze(double[] open, double[] high, double[] low,
                                         double[] close, double[] volume,
                                         int listedTradingDays, AiguTuning tuning) {
        tuning = tuning == null ? AiguTuning.DEFAULT : tuning;
        int n = minLength(open, high, low, close, volume);
        if (n < 3) {
            return AiguAssessment.empty(n, "K 线不足 3 根，无法做艾古结构诊断");
        }
        // R6 的适用区间是上市 2–60 个交易日；短历史只跑 R6，
        // 不能让 MIN_BARS=60 把次新股通道整体挡死。
        if (n < MIN_BARS) {
            if (listedTradingDays >= 2 && listedTradingDays <= 60) {
                return analyzeIpo(open, high, low, close, volume, n, listedTradingDays);
            }
            return AiguAssessment.empty(n,
                "K 线不足 " + MIN_BARS + " 根，且非次新股短历史，无法做艾古结构诊断");
        }

        double now = close[n - 1];
        var range = range(high, low, close, volume, n, tuning);
        double volRatio = ratio(volume[n - 1], avg(volume, n - 21, n - 2));
        double volTrend = ratio(avg(volume, n - 6, n - 1), avg(volume, n - 21, n - 2));
        double rsi = rsi(close, n, RSI_PERIOD);
        double bias20 = ratio(now, avg(close, n - 20, n - 1)) - 1;
        double ret20 = ratio(now, close[Math.max(0, n - 21)]) - 1;
        double ret60 = ratio(now, close[Math.max(0, n - 61)]) - 1;
        double atrPct = atrPct(high, low, close, n, ATR_PERIOD);
        var supply = supply(high, low, close, volume, n);
        var wave = wave(close, volume, n);
        double bodyRatio = bodyRatio(open[n - 1], close[n - 1], high[n - 1], low[n - 1]);
        double upperShadow = upperShadow(open[n - 1], close[n - 1], high[n - 1], low[n - 1]);
        double closePos = closePosition(close[n - 1], high[n - 1], low[n - 1]);
        boolean falseBreakout = falseBreakout(high, close, n);
        int listed = listedTradingDays < 0 ? -1 : listedTradingDays;

        var primitives = new AiguPrimitives(n, now, supply.profitRatio(),
            supply.overheadSupply(), supply.nearestDistancePct(), range.days(),
            range.widthPct(), range.driftPct(), range.top(), range.bottom(),
            range.volumeRatio(), volRatio, volTrend, rsi, bias20, ret20, ret60,
            atrPct, wave.clear(), wave.direction(), wave.legs(), listed,
            bodyRatio, upperShadow, closePos, falseBreakout);

        var r1 = r1(high, low, close, volume, n, range, volRatio, atrPct, tuning);
        var r2 = r2(open, high, low, close, volume, n, volRatio);
        var r3 = r3(open, high, low, close, volume, n, rsi, volRatio);
        var r4 = r4(high, low, close, volume, n, tuning);
        var r5 = r5(wave, r2);
        var r6 = r6(open, high, low, close, volume, n, listed);
        var r7 = r7(high, close, volume, n, rsi, bias20, supply.profitRatio(), volTrend);
        var r8 = r8(low, close, volume, n, volTrend);
        var intradayVeto = intradayVeto(upperShadow, closePos, falseBreakout, volRatio, rsi);
        var supplyVeto = supplyVeto(supply);

        var signals = new AiguSignals(r1, r2, r3, r4, r5, r6, r7, r8,
            intradayVeto, supplyVeto);
        return assessment(primitives, signals);
    }

    /**
     * 次新股短历史：只计算 R6，其他信号统一 inactive。
     *
     * <p>原文 R6 覆盖上市 2–60 个交易日；这段区间没有足够的 60 日窗口去算
     * 区间/供给/浪形，所以不能套用完整分析器，只能做 R6 的模板匹配。
     */
    private static AiguAssessment analyzeIpo(double[] open, double[] high, double[] low,
                                             double[] close, double[] volume,
                                             int n, int listedTradingDays) {
        var r6 = r6(open, high, low, close, volume, n, listedTradingDays);
        var off = AiguSignals.Signal.inactive("短历史只计算 R6");
        var signals = new AiguSignals(off, off, off, off, off, r6, off, off, off, off);
        var primitives = AiguPrimitives.unavailable(n);
        if (r6.active()) {
            return new AiguAssessment(primitives, signals,
                AiguAssessment.Regime.BOTTOM_REVERSAL, AiguAssessment.Direction.BULL,
                r6.strength(), List.of(r6.reason()),
                List.of("跌破首日长阴低点，R6 失效"));
        }
        return new AiguAssessment(primitives, signals,
            AiguAssessment.Regime.NO_TRADE, AiguAssessment.Direction.NEUTRAL,
            0, List.of(r6.reason()), List.of());
    }

    // ── R1–R8 ──────────────────────────────────────────────────

    private static AiguSignals.Signal r1(double[] high, double[] low, double[] close,
                                         double[] volume, int n, RangeState range,
                                         double volRatio, double atrPct,
                                         AiguTuning tuning) {
        double dayRange = ratio(high[n - 1] - low[n - 1], close[n - 1]);
        // 原文是“区间内 振幅>ATR×k 且 V>MA×1.5 持续 K 根”，
        // 不是只数今天这一根；否则单日脉冲会被误判成持续放量滞涨。
        boolean persistent = true;
        for (int k = 0; k < tuning.r1PersistBars(); k++) {
            int i = n - 1 - k;
            if (i < 1) {
                persistent = false;
                break;
            }
            double barRange = ratio(high[i] - low[i], close[i]);
            double barVol = ratio(volume[i], avg(volume, i - 21, i - 1));
            if (barRange < Math.max(0.03, atrPct * tuning.r1AmplitudeAtrMult())
                || barVol < tuning.r1VolumeMult()
                || close[i] > range.top() * (1 - tuning.r1CloseBelowTop())) {
                persistent = false;
                break;
            }
        }
        boolean active = range.days() >= tuning.r1MinRangeDays()
            && range.widthPct() <= tuning.r1MaxRangeWidth()
            && persistent
            && volRatio >= tuning.r1VolumeMult()
            && close[n - 1] <= range.top() * (1 - tuning.r1CloseBelowTop());
        if (!active) return AiguSignals.Signal.inactive("区间/持续放量/滞涨条件未同时满足");
        double strength = 50 + Math.min(25, (volRatio - tuning.r1VolumeMult()) * 20)
            + Math.min(25, dayRange / Math.max(0.01, atrPct) * 8)
            + (tuning.r1PersistBars() - 1) * 3;
        return AiguSignals.Signal.active(strength,
            String.format(Locale.ROOT,
                "震荡放量滞涨持续%d日：区间%d日/宽%.1f%%，当日振幅%.1f%%，量比%.1f，未破上沿；"
                    + "已有仓应平仓，向上突破反是卖点",
                tuning.r1PersistBars(), range.days(), range.widthPct() * 100,
                dayRange * 100, volRatio));
    }

    private static AiguSignals.Signal r2(double[] open, double[] high, double[] low,
                                         double[] close, double[] volume, int n,
                                         double volRatio) {
        boolean downtrend = close[n - 1] < avg(close, n - 60, n - 1)
            && (n < 21 || close[n - 1] < close[n - 21]);
        // 原文量化的 R2 是“放量长阳反包前阴”：实体 >0.7、V>MA×2、
        // 收盘 ≥ 前一根阴线的开盘价。不是只看吞没/长下影。
        int priorBear = -1;
        for (int i = n - 2; i >= Math.max(0, n - 6); i--) {
            if (close[i] < open[i]) {
                priorBear = i;
                break;
            }
        }
        boolean bodyStrong = bodyRatio(open[n - 1], close[n - 1],
            high[n - 1], low[n - 1]) >= R2_BODY_MIN;
        boolean longBull = close[n - 1] > open[n - 1];
        boolean active = downtrend && longBull && bodyStrong
            && volRatio >= R2_VOLUME_MULT
            && priorBear >= 0
            && close[n - 1] >= open[priorBear];
        if (!active) {
            return AiguSignals.Signal.inactive(
                "非下跌趋势中的放量长阳反包（实体≥0.7/V≥2倍/收盘≥前阴开盘）");
        }
        boolean engulf = bullishEngulfing(open, close, n);
        boolean morningStar = n >= 3
            && close[n - 2] < open[n - 2]
            && bodyRatio(open[n - 2], close[n - 2], high[n - 2], low[n - 2]) <= 0.4
            && close[n - 1] > (open[n - 2] + close[n - 2]) / 2;
        String shape = engulf ? "吞没" : morningStar ? "晨星" : "长阳反包";
        double strength = 65 + Math.min(20, (volRatio - R2_VOLUME_MULT) * 15)
            + (engulf ? 10 : morningStar ? 8 : 5);
        return AiguSignals.Signal.active(strength,
            String.format(Locale.ROOT,
                "多头有效逆击：%s，实体%.2f，量比%.1f，收盘站上前阴开盘",
                shape, bodyRatio(open[n - 1], close[n - 1], high[n - 1], low[n - 1]),
                volRatio));
    }

    private static AiguSignals.Signal r3(double[] open, double[] high, double[] low,
                                         double[] close, double[] volume, int n,
                                         double rsi, double volRatio) {
        // 原文是“强势股进入超买”，回吐日当天 RSI 可能已回落；
        // 因此看前一日或当日任一处于超买区。
        boolean overbought = rsi >= 70 || rsi(close, n - 1, RSI_PERIOD) >= 70;
        // 超买区的“横盘”看最近 10 日宽度，而不是要求整段无漂移：
        // 主升后的横盘可以是缓坡，range() 的回归漂移门槛会把它排除。
        boolean tight = recentWidthBefore(high, low, close, n, 10) <= 0.05;
        // 缩量看“今天之前”的均量趋势；把今天的大阳量算进去会把回吐日误判成放量。
        boolean dry = ratio(avg(volume, n - 6, n - 2),
            avg(volume, n - 21, n - 2)) <= 0.85;
        boolean shakeout = n >= 2
            && open[n - 1] < close[n - 2] * (1 - R3_GAP_DOWN)
            && close[n - 1] > open[n - 1]
            && bodyRatio(open[n - 1], close[n - 1], high[n - 1], low[n - 1]) >= R3_BODY_MIN
            && close[n - 1] >= close[n - 2] * 0.99
            && volRatio >= R3_VOLUME_MULT;
        boolean active = overbought && tight && dry && shakeout;
        if (!active) {
            return AiguSignals.Signal.inactive(
                "超买区缩量横盘/大幅低开高走中阳/放量未同时出现");
        }
        return AiguSignals.Signal.active(70,
            "超买区缩量横盘后大幅低开高走中阳放量，空头回吐完成");
    }

    /** R4 的可解释指标；校准工具直接读取，不需要解析 reason 字符串。 */
    public record AiguR4Metrics(boolean active, double strength,
                                double lowDiffPct, int leftSpan, int rightSpan,
                                double spanRatio, double leftRightVolumeRatio,
                                double neckline, double necklineBreakPct,
                                double breakoutVolumeRatio, double rightLowHold,
                                int rightAge) {
        static AiguR4Metrics inactive() {
            return new AiguR4Metrics(false, 0, Double.NaN, 0, 0,
                Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN, 0);
        }
    }

    /**
     * R4 双底检测与可解释强度。校准工具通过 tuning 扫描阈值；生产默认用
     * {@link AiguTuning#DEFAULT}。
     */
    public static AiguR4Metrics r4Metrics(double[] high, double[] low, double[] close,
                                          double[] volume, int n, AiguTuning tuning) {
        tuning = tuning == null ? AiguTuning.DEFAULT : tuning;
        int from = Math.max(0, n - 120);
        var mins = new ArrayList<Integer>();
        for (int i = from + 2; i < n - 2; i++) {
            if (low[i] <= low[i - 1] && low[i] <= low[i + 1]
                && low[i] <= low[i - 2] && low[i] <= low[i + 2]) {
                mins.add(i);
            }
        }
        // 不取“第一个低点”，而是枚举相似低点对：横盘区自身的 104 小坑
        // 会抢在真正双底之前，第一版因此永远配不上。
        AiguR4Metrics best = null;
        for (int a = 0; a < mins.size(); a++) {
            int i = mins.get(a);
            for (int b = a + 1; b < mins.size(); b++) {
                int j = mins.get(b);
                if (j - i < tuning.r4MinSpanBars()) continue;
                double b1 = low[i];
                double b2 = low[j];
                double lowDiff = Math.abs(b2 - b1) / Math.max(b1, 1e-9);
                if (lowDiff > tuning.r4MaxLowDiff()) continue;
                double rightLowHold = b2 / Math.max(b1, 1e-9);
                if (rightLowHold < tuning.r4MinRightLowHold()) continue;

                // 原文：左底时间跨度 > 右底，左底量小、右底突破放量明显。
                // 这里用“左底到右底”对比“右底到突破”的跨度，并用低点附近均量
                // 近似左/右底量能；头肩底暂未实现，双底优先（原文称双底最优）。
                int leftSpan = j - i;
                int rightSpan = n - 1 - j;
                double spanRatio = rightSpan <= 0
                    ? Double.POSITIVE_INFINITY
                    : leftSpan / (double) rightSpan;
                if (spanRatio <= tuning.r4MinSpanRatio()) continue;
                double leftVol = avg(volume, i - 2, i + 2);
                double rightVol = avg(volume, j - 2, j + 2);
                double leftRight = rightVol <= 0 ? 1 : leftVol / rightVol;
                if (leftRight < tuning.r4MinLeftVolumeRatio()
                    || leftRight > tuning.r4MaxLeftVolumeRatio()) continue;

                double neckline = 0;
                for (int k = i; k <= j; k++) neckline = Math.max(neckline, high[k]);
                if (neckline <= 0) continue;
                double breakPct = close[n - 1] / neckline - 1;
                if (breakPct <= tuning.r4MinNecklineBreak()
                    || breakPct > tuning.r4MaxNecklineBreak()) continue;
                double volRatio = ratio(volume[n - 1], avg(volume, n - 21, n - 2));
                if (volRatio < tuning.r4MinBreakoutVolume()
                    || volRatio > tuning.r4MaxBreakoutVolume()) continue;
                if (rightSpan > tuning.r4MaxRightAge()) continue;

                // 校准结论：R4 自身特征没有稳定的单调排序能力；
                // 不再用“突破量/颈线突破越大越强”的伪强度，只用阈值过滤。
                var m = new AiguR4Metrics(true, 60, lowDiff, leftSpan, rightSpan,
                    spanRatio, leftRight, neckline, breakPct, volRatio,
                    rightLowHold, rightSpan);
                if (best == null || m.necklineBreakPct() > best.necklineBreakPct()) {
                    best = m;
                }
            }
        }
        return best != null ? best : AiguR4Metrics.inactive();
    }

    private static AiguSignals.Signal r4(double[] high, double[] low, double[] close,
                                         double[] volume, int n, AiguTuning tuning) {
        var m = r4Metrics(high, low, close, volume, n, tuning);
        if (!m.active()) {
            return AiguSignals.Signal.inactive("双底/颈线突破/放量未同时满足");
        }
        return AiguSignals.Signal.active(m.strength(),
            String.format(Locale.ROOT,
                "双底：颈线%.2f，突破%.1f%%，量比%.1f，左/右量%.2f，跨度%.2f"
                    + "（阈值过滤通过；R4强度未校准）",
                m.neckline(), m.necklineBreakPct() * 100, m.breakoutVolumeRatio(),
                m.leftRightVolumeRatio(), m.spanRatio()));
    }

    private static AiguSignals.Signal r5(WaveState wave, AiguSignals.Signal r2) {
        boolean active = wave.clear() && "DOWN".equals(wave.direction())
            && wave.legs() >= 3
            && wave.slopeDecay() && wave.volumeDecay()
            && r2.active();
        if (!active) {
            return AiguSignals.Signal.inactive(
                "三浪下跌不清晰/斜率或量能未递减/末端无放量逆击");
        }
        return AiguSignals.Signal.active(75,
            "空头三浪斜率与量能递减后出现放量逆击，底部反转窗口");
    }

    private static AiguSignals.Signal r6(double[] open, double[] high, double[] low,
                                         double[] close, double[] volume, int n,
                                         int listedDays) {
        if (listedDays < 2 || listedDays > 60) {
            return AiguSignals.Signal.inactive("非次新股区间");
        }
        int start = Math.max(0, n - listedDays);
        if (start >= n - 2) return AiguSignals.Signal.inactive("次新股 K 线不足");
        boolean firstBear = close[start] < open[start]
            && bodyRatio(open[start], close[start], high[start], low[start]) >= 0.5;
        // 涨停阈值按主板 9.5% 代理；ST/创业板/科创板需按板块涨跌幅再校准。
        boolean limitUp = start + 1 < n
            && close[start + 1] >= close[start] * 1.095
            && bodyRatio(open[start + 1], close[start + 1],
                high[start + 1], low[start + 1]) >= 0.7
            && close[start + 1] >= open[start];
        // “光头长阳”：上影很短、实体强、收盘站上前阴开盘。
        boolean baldBull = start + 1 < n
            && upperShadow(open[start + 1], close[start + 1],
                high[start + 1], low[start + 1]) <= 0.10
            && bodyRatio(open[start + 1], close[start + 1],
                high[start + 1], low[start + 1]) >= 0.60
            && close[start + 1] >= open[start];
        boolean morningStar = start + 2 < n
            && firstBear
            && bodyRatio(open[start + 1], close[start + 1], high[start + 1], low[start + 1]) <= 0.35
            && close[start + 2] > open[start + 2]
            && close[start + 2] > (open[start] + close[start]) / 2
            && volume[start + 2] >= avg(volume, Math.max(0, start - 5), start + 1);
        boolean multiVanguard = start + 2 < n
            && close[start] > open[start] && close[start + 1] > open[start + 1]
            && close[start + 2] > open[start + 2]
            && close[start + 2] > close[start + 1] && close[start + 1] > close[start]
            && volume[start + 2] >= avg(volume, start, start + 1);
        boolean active = firstBear && (limitUp || baldBull || morningStar || multiVanguard);
        if (!active) return AiguSignals.Signal.inactive("次新股首日长阴后的反转组合未出现");
        return AiguSignals.Signal.active(60,
            "次新股首日长阴后的涨停逆击/光头长阳/晨星/多方尖兵组合");
    }

    private static AiguSignals.Signal r7(double[] high, double[] close, double[] volume,
                                         int n, double rsi, double bias20,
                                         double profitRatio, double volTrend) {
        boolean overbought = rsi >= 70 || bias20 >= 0.08;
        boolean newHigh = close[n - 1] >= max(high, Math.max(0, n - 21), n - 2);
        // 原文：超买区“反复放量上攻”消化获利盘，随后“缩量上涨”。
        // 旧实现只数 10 日涨跌量比，抓不到这个先后顺序。
        int attackDays = 0;
        for (int i = Math.max(1, n - R7_ATTACK_LOOKBACK); i < n; i++) {
            double v = ratio(volume[i], avg(volume, i - 21, i - 1));
            if (v >= R7_ATTACK_VOLUME && close[i] > close[i - 1]) attackDays++;
        }
        boolean repeatedAttack = attackDays >= 2;
        double recentVol = avg(volume, n - 3, n - 1);
        double priorVol = avg(volume, n - 10, n - 4);
        boolean shrinkRise = priorVol > 0
            && recentVol <= priorVol * R7_SHRINK_RATIO
            && close[n - 1] > close[n - 2];
        boolean active = overbought && newHigh && repeatedAttack && shrinkRise
            && profitRatio >= 0.55;
        if (!active) {
            return AiguSignals.Signal.inactive(
                "超买区反复放量上攻后缩量上涨/获利盘条件未同时满足");
        }
        double strength = 65 + Math.min(15, attackDays * 2);
        return AiguSignals.Signal.active(strength,
            String.format(Locale.ROOT,
                "超买区反复放量%d日后缩量上涨，获利盘%.2f，强势延续（量趋势%.2f）",
                attackDays, profitRatio, volTrend));
    }

    private static AiguSignals.Signal r8(double[] low, double[] close, double[] volume,
                                         int n, double volTrend) {
        boolean newLow = low[n - 1] <= min(low, Math.max(0, n - 61), n - 2);
        boolean volNewLow = volume[n - 1] <= min(volume, Math.max(0, n - 21), n - 2);
        boolean active = newLow && (volNewLow || volTrend <= 0.7);
        if (!active) return AiguSignals.Signal.inactive("未出现缩量新低");
        return AiguSignals.Signal.active(55,
            "缩量下跌创新低，空头健康释放，等待放量逆击确认");
    }

    // ── 否决项 ──────────────────────────────────────────────────

    private static AiguSignals.Signal intradayVeto(double upperShadow, double closePos,
                                                    boolean falseBreakout, double volRatio,
                                                    double rsi) {
        boolean longUpper = upperShadow >= 0.6 && closePos <= 0.3;
        boolean veto = volRatio >= 1.5 && (longUpper || falseBreakout);
        // 超买区的良性回吐：缩量、非长上影，不按“分时深砸”处理。
        if (rsi >= 70 && volRatio < 1.0 && upperShadow < 0.6) veto = false;
        if (!veto) return AiguSignals.Signal.inactive("无放量长上影/假突破");
        return AiguSignals.Signal.active(80,
            String.format(Locale.ROOT,
                "日线代理一票否决：上影%.2f/收盘位置%.2f/假突破=%s/量比%.1f",
                upperShadow, closePos, falseBreakout, volRatio));
    }

    private static AiguSignals.Signal supplyVeto(Supply supply) {
        if (Double.isNaN(supply.nearestDistancePct())) {
            return AiguSignals.Signal.inactive("上方没有明显供给桶");
        }
        boolean active = supply.overheadSupply() >= 0.35
            && supply.nearestDistancePct() <= 0.05;
        if (!active) return AiguSignals.Signal.inactive("上方供给不近/不重");
        return AiguSignals.Signal.active(65,
            String.format(Locale.ROOT,
                "上方供给否决：获利盘上方还有%.0f%%衰减量，最近供给距现价%.1f%%",
                supply.overheadSupply() * 100, supply.nearestDistancePct() * 100));
    }

    // ── 评估合成 ────────────────────────────────────────────────

    private static AiguAssessment assessment(AiguPrimitives p, AiguSignals s) {
        var reasons = new ArrayList<String>();
        var invalidation = new ArrayList<String>();
        for (var signal : s.all()) {
            if (signal.active()) reasons.add(signal.reason());
        }

        AiguAssessment.Regime regime;
        AiguAssessment.Direction direction;
        double confidence;

        if (s.r1BearishCongestion().active()) {
            regime = AiguAssessment.Regime.DISTRIBUTION;
            direction = AiguAssessment.Direction.BEAR;
            confidence = s.r1BearishCongestion().strength();
            invalidation.add("放量突破盘整上沿并站稳，R1 失效");
        } else if (s.intradayVeto().active() || s.supplyVeto().active()) {
            regime = AiguAssessment.Regime.NO_TRADE;
            direction = AiguAssessment.Direction.NEUTRAL;
            confidence = Math.max(s.intradayVeto().strength(), s.supplyVeto().strength());
            invalidation.add("长上影/假突破被修复，或上方供给被放量消化");
        } else if (s.r2BullReversal().active() || s.r4DoubleBottom().active()
                || s.r5ThreeWaveDown().active() || s.r6IpoPattern().active()
                || s.r3ShakeoutDone().active()) {
            regime = AiguAssessment.Regime.BOTTOM_REVERSAL;
            direction = AiguAssessment.Direction.BULL;
            confidence = bullishConfidence(s);
            invalidation.add("跌破逆击日低点/双底右底，反转结构失效");
        } else if (s.r7StrongBull().active()) {
            regime = AiguAssessment.Regime.TREND_CONTINUATION;
            direction = AiguAssessment.Direction.BULL;
            confidence = s.r7StrongBull().strength();
            invalidation.add("放量长阴或跌破 20 日均线，强势延续失效");
        } else if (s.r8HealthyBearExhaust().active()) {
            regime = AiguAssessment.Regime.NO_TRADE;
            direction = AiguAssessment.Direction.NEUTRAL;
            confidence = s.r8HealthyBearExhaust().strength();
            reasons.add("空头衰竭只是前兆，需等放量逆击/双底确认");
            invalidation.add("继续放量下跌，缩量衰竭被破坏");
        } else {
            regime = AiguAssessment.Regime.NO_TRADE;
            direction = AiguAssessment.Direction.NEUTRAL;
            confidence = 25;
            reasons.add("无清晰艾古结构，空仓等待");
            invalidation.add("出现 R2/R4/R5/R7 等清晰结构");
        }
        return new AiguAssessment(p, s, regime, direction, confidence, reasons, invalidation);
    }

    private static double bullishConfidence(AiguSignals s) {
        double sum = 0;
        int n = 0;
        for (var signal : List.of(s.r2BullReversal(), s.r3ShakeoutDone(),
            s.r4DoubleBottom(), s.r5ThreeWaveDown(), s.r6IpoPattern(), s.r7StrongBull())) {
            if (signal.active()) {
                sum += signal.strength();
                n++;
            }
        }
        return n == 0 ? 0 : FactorMath.clamp(sum / n + (n - 1) * 8);
    }

    // ── 基元计算 ────────────────────────────────────────────────

    private record RangeState(int days, double widthPct, double driftPct,
                              double top, double bottom, double volumeRatio) {}

    private static RangeState range(double[] high, double[] low, double[] close,
                                    double[] volume, int n, AiguTuning tuning) {
        RangeState best = null;
        for (int len = tuning.r1MinRangeDays();
             len <= Math.min(tuning.r1MaxRangeDays(), n); len++) {
            int from = n - len;
            double hi = max(high, from, n - 1);
            double lo = min(low, from, n - 1);
            double mid = (hi + lo) / 2;
            if (mid <= 0) continue;
            double width = (hi - lo) / mid;
            double drift = Math.abs(slope(close, from, n - 1)) * len / mid;
            if (width <= tuning.r1MaxRangeWidth() && drift <= Math.max(0.03, width * 0.5)) {
                int headEnd = Math.min(n - 1, from + 9);
                int tailFrom = Math.max(from, n - 10);
                double head = avg(volume, from, headEnd);
                double tail = avg(volume, tailFrom, n - 1);
                best = new RangeState(len, width, drift, hi, lo, ratio(tail, head));
            }
        }
        if (best != null) return best;
        int from = Math.max(0, n - tuning.r1MinRangeDays());
        return new RangeState(0, ratio(max(high, from, n - 1) - min(low, from, n - 1),
            close[n - 1]), 0, max(high, from, n - 1), min(low, from, n - 1), 1);
    }

    private record Supply(double profitRatio, double overheadSupply, double nearestDistancePct) {}

    private static Supply supply(double[] high, double[] low, double[] close,
                                 double[] volume, int n) {
        int from = Math.max(0, n - SUPPLY_LOOKBACK);
        var buckets = new TreeMap<Double, Double>();
        double total = 0;
        for (int i = from; i < n; i++) {
            double tp = (high[i] + low[i] + close[i]) / 3;
            double age = n - 1 - i;
            double w = volume[i] * Math.pow(0.5, age / SUPPLY_HALF_LIFE);
            if (w <= 0) continue;
            buckets.merge(tp, w, Double::sum);
            total += w;
        }
        if (total <= 0) return new Supply(0.5, 0.5, Double.NaN);
        double below = 0;
        double overhead = 0;
        double maxAbove = 0;
        for (var e : buckets.entrySet()) {
            if (e.getKey() <= close[n - 1]) below += e.getValue();
            else {
                overhead += e.getValue();
                maxAbove = Math.max(maxAbove, e.getValue());
            }
        }
        double nearest = Double.NaN;
        for (var e : buckets.tailMap(close[n - 1], false).entrySet()) {
            if (e.getValue() >= Math.max(maxAbove * 0.5, total * 0.02)) {
                nearest = (e.getKey() - close[n - 1]) / close[n - 1];
                break;
            }
        }
        return new Supply(below / total, overhead / total, nearest);
    }

    private record Pivot(int index, double price, boolean high) {}

    private record WaveState(boolean clear, String direction, int legs,
                             boolean slopeDecay, boolean volumeDecay) {}

    private static WaveState wave(double[] close, double[] volume, int n) {
        int from = Math.max(0, n - 120);
        var pivots = new ArrayList<Pivot>();
        int trend = 0;
        double last = close[from];
        int lastIdx = from;
        for (int i = from + 1; i < n; i++) {
            double c = close[i];
            if (trend >= 0) {
                if (c > last) {
                    last = c;
                    lastIdx = i;
                } else if (c < last * (1 - WAVE_PIVOT_PCT)) {
                    pivots.add(new Pivot(lastIdx, last, true));
                    trend = -1;
                    last = c;
                    lastIdx = i;
                }
            } else {
                if (c < last) {
                    last = c;
                    lastIdx = i;
                } else if (c > last * (1 + WAVE_PIVOT_PCT)) {
                    pivots.add(new Pivot(lastIdx, last, false));
                    trend = 1;
                    last = c;
                    lastIdx = i;
                }
            }
        }
        if (pivots.size() < 6) return new WaveState(false, "NONE", 0, false, false);
        // 从最近一段往前找“最近一个完整的六拐点结构”：
        // 末端已经出现反弹高点时，只看最后 6 个点会把 high-low 交替错位，
        // 从而错过刚刚完成的下跌三浪。
        for (int start = pivots.size() - 6; start >= 0; start--) {
            var p = pivots.subList(start, start + 6);
            boolean down = p.get(0).high() && !p.get(1).high() && p.get(2).high()
                && !p.get(3).high() && p.get(4).high() && !p.get(5).high()
                && p.get(1).price() > p.get(3).price() && p.get(3).price() > p.get(5).price()
                && p.get(0).price() > p.get(2).price() && p.get(2).price() > p.get(4).price();
            boolean up = !p.get(0).high() && p.get(1).high() && !p.get(2).high()
                && p.get(3).high() && !p.get(4).high() && p.get(5).high()
                && p.get(1).price() > p.get(3).price() && p.get(3).price() > p.get(5).price()
                && p.get(0).price() < p.get(2).price() && p.get(2).price() < p.get(4).price();
            if (down) {
                double leg1 = p.get(0).price() - p.get(1).price();
                double leg2 = p.get(2).price() - p.get(3).price();
                double leg3 = p.get(4).price() - p.get(5).price();
                boolean slopeDecay = leg1 >= leg2 * 0.9 && leg2 >= leg3 * 0.9;
                double v1 = avg(volume, p.get(0).index(), p.get(1).index());
                double v2 = avg(volume, p.get(2).index(), p.get(3).index());
                double v3 = avg(volume, p.get(4).index(), p.get(5).index());
                boolean volumeDecay = v1 >= v2 * 0.9 && v2 >= v3 * 0.9;
                return new WaveState(true, "DOWN", 3, slopeDecay, volumeDecay);
            }
            if (up) return new WaveState(true, "UP", 3, false, false);
        }
        return new WaveState(false, "NONE", 0, false, false);
    }

    // ── K 线/统计工具 ───────────────────────────────────────────

    private static boolean bullishEngulfing(double[] open, double[] close, int n) {
        return n >= 2 && close[n - 1] > open[n - 1]
            && close[n - 2] < open[n - 2]
            && close[n - 1] >= open[n - 2]
            && open[n - 1] <= close[n - 2];
    }

    private static boolean falseBreakout(double[] high, double[] close, int n) {
        if (n < 21) return false;
        double prior = max(high, n - 21, n - 2);
        return high[n - 1] > prior && close[n - 1] <= prior;
    }

    private static double bodyRatio(double open, double close, double high, double low) {
        double range = high - low;
        return range <= 0 ? 0 : Math.abs(close - open) / range;
    }

    private static double upperShadow(double open, double close, double high, double low) {
        double range = high - low;
        return range <= 0 ? 0 : (high - Math.max(open, close)) / range;
    }

    private static double lowerShadow(double open, double close, double high, double low) {
        double range = high - low;
        return range <= 0 ? 0 : (Math.min(open, close) - low) / range;
    }

    private static double closePosition(double close, double high, double low) {
        double range = high - low;
        return range <= 0 ? 0.5 : (close - low) / range;
    }

    private static double recentWidthBefore(double[] high, double[] low, double[] close,
                                            int n, int days) {
        int to = n - 2;
        int from = Math.max(0, to - days + 1);
        if (to < from) return 1;
        double hi = max(high, from, to);
        double lo = min(low, from, to);
        return close[to] <= 0 ? 1 : (hi - lo) / close[to];
    }

    private static double rsi(double[] close, int n, int period) {
        if (n <= period) return 50;
        double gain = 0;
        double loss = 0;
        for (int i = n - period; i < n; i++) {
            double d = close[i] - close[i - 1];
            if (d > 0) gain += d;
            else loss -= d;
        }
        if (loss <= 0) return 100;
        double rs = (gain / period) / (loss / period);
        return 100 - 100 / (1 + rs);
    }

    private static double atrPct(double[] high, double[] low, double[] close,
                                 int n, int period) {
        if (n < 2) return 0;
        double sum = 0;
        int count = 0;
        for (int i = Math.max(1, n - period); i < n; i++) {
            double tr = Math.max(high[i] - low[i],
                Math.max(Math.abs(high[i] - close[i - 1]), Math.abs(low[i] - close[i - 1])));
            sum += tr;
            count++;
        }
        return close[n - 1] <= 0 || count == 0 ? 0 : sum / count / close[n - 1];
    }

    private static double slope(double[] a, int from, int to) {
        int n = to - from + 1;
        if (n < 2) return 0;
        double sx = 0, sy = 0, sxy = 0, sxx = 0;
        for (int i = from; i <= to; i++) {
            double x = i - from;
            sx += x;
            sy += a[i];
            sxy += x * a[i];
            sxx += x * x;
        }
        double den = n * sxx - sx * sx;
        return Math.abs(den) < 1e-9 ? 0 : (n * sxy - sx * sy) / den;
    }

    private static double avg(double[] a, int from, int to) {
        if (a.length == 0) return 0;
        from = Math.max(0, from);
        to = Math.min(a.length - 1, to);
        if (from > to) return 0;
        double sum = 0;
        for (int i = from; i <= to; i++) sum += a[i];
        return sum / (to - from + 1);
    }

    private static double max(double[] a, int from, int to) {
        from = Math.max(0, from);
        to = Math.min(a.length - 1, to);
        double v = -Double.MAX_VALUE;
        for (int i = from; i <= to; i++) v = Math.max(v, a[i]);
        return v;
    }

    private static double min(double[] a, int from, int to) {
        from = Math.max(0, from);
        to = Math.min(a.length - 1, to);
        double v = Double.MAX_VALUE;
        for (int i = from; i <= to; i++) v = Math.min(v, a[i]);
        return v;
    }

    private static double ratio(double a, double b) {
        if (!Double.isFinite(a) || !Double.isFinite(b) || Math.abs(b) < 1e-12) return 1;
        return a / b;
    }

    private static int minLength(double[]... arrays) {
        int n = Integer.MAX_VALUE;
        for (var a : arrays) {
            if (a == null) return 0;
            n = Math.min(n, a.length);
        }
        return n == Integer.MAX_VALUE ? 0 : n;
    }
}
