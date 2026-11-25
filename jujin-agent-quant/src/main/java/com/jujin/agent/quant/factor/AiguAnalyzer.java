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
 * <h3>Phase 1 边界</h3>
 * <ul>
 *   <li>只实现 R1–R8 与两个否决项；不改变现有 {@code AiguStrategy} 的交易行为。</li>
 *   <li>获利盘/供给地图是成交量衰减近似，不是真实筹码分布；调用方必须固定价格口径。</li>
 *   <li>没有历史分钟线：R6 与“分时一票否决”用日线代理，置信度不能当成分钟级证据。</li>
 * </ul>
 */
public final class AiguAnalyzer {

    /** R1 盘整窗口的最小长度。 */
    private static final int MIN_BARS = 60;
    private static final int RANGE_MIN = 20;
    private static final int RANGE_MAX = 120;
    private static final int RSI_PERIOD = 14;
    private static final int ATR_PERIOD = 14;
    private static final int SUPPLY_LOOKBACK = 250;
    private static final double SUPPLY_HALF_LIFE = 60.0;
    private static final double WAVE_PIVOT_PCT = 0.04;

    private AiguAnalyzer() {}

    public static AiguAssessment analyze(List<KLineBar> bars, int listedTradingDays) {
        if (bars == null || bars.size() < MIN_BARS) {
            return AiguAssessment.empty(bars == null ? 0 : bars.size(),
                "K 线不足 " + MIN_BARS + " 根，无法做艾古结构诊断");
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
        return analyze(open, high, low, close, volume, listedTradingDays);
    }

    /**
     * @param listedTradingDays 距上市交易日数；未知传 -1（R6 不激活）
     */
    public static AiguAssessment analyze(double[] open, double[] high, double[] low,
                                         double[] close, double[] volume,
                                         int listedTradingDays) {
        int n = minLength(open, high, low, close, volume);
        if (n < MIN_BARS) {
            return AiguAssessment.empty(n, "K 线不足 " + MIN_BARS + " 根，无法做艾古结构诊断");
        }

        double now = close[n - 1];
        var range = range(high, low, close, volume, n);
        double volRatio = ratio(volume[n - 1], avg(volume, n - 21, n - 2));
        double volTrend = ratio(avg(volume, n - 6, n - 1), avg(volume, n - 21, n - 2));
        double rsi = rsi(close, n, RSI_PERIOD);
        double bias20 = ratio(now, avg(close, n - 20, n - 1)) - 1;
        double ret20 = ratio(now, close[Math.max(0, n - 21)]) - 1;
        double ret60 = ratio(now, close[Math.max(0, n - 61)]) - 1;
        double atrPct = atrPct(high, low, close, n, ATR_PERIOD);
        var supply = supply(high, low, close, volume, n);
        var wave = wave(close, n);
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

        var r1 = r1(high, low, close, n, range, volRatio, atrPct);
        var r2 = r2(open, high, low, close, volume, n, volRatio);
        var r3 = r3(open, high, low, close, volume, n, rsi, volRatio);
        var r4 = r4(high, low, close, n, volRatio);
        var r5 = r5(wave, r2);
        var r6 = r6(open, high, low, close, n, listed);
        var r7 = r7(high, close, volume, n, rsi, bias20, supply.profitRatio(), volTrend);
        var r8 = r8(low, close, volume, n, volTrend);
        var intradayVeto = intradayVeto(upperShadow, closePos, falseBreakout, volRatio, rsi);
        var supplyVeto = supplyVeto(supply);

        var signals = new AiguSignals(r1, r2, r3, r4, r5, r6, r7, r8,
            intradayVeto, supplyVeto);
        return assessment(primitives, signals);
    }

    // ── R1–R8 ──────────────────────────────────────────────────

    private static AiguSignals.Signal r1(double[] high, double[] low, double[] close,
                                         int n, RangeState range,
                                         double volRatio, double atrPct) {
        double dayRange = ratio(high[n - 1] - low[n - 1], close[n - 1]);
        boolean active = range.days() >= RANGE_MIN
            && range.widthPct() <= 0.18
            && dayRange >= Math.max(0.03, atrPct * 1.4)
            && volRatio >= 1.5
            && close[n - 1] <= range.top() * 0.995;
        if (!active) return AiguSignals.Signal.inactive("区间/量能/滞涨条件未同时满足");
        double strength = 50 + Math.min(25, (volRatio - 1.5) * 20)
            + Math.min(25, dayRange / Math.max(0.01, atrPct) * 8);
        return AiguSignals.Signal.active(strength,
            String.format(Locale.ROOT,
                "震荡放量滞涨：区间%d日/宽%.1f%%，当日振幅%.1f%%，量比%.1f，未破上沿",
                range.days(), range.widthPct() * 100, dayRange * 100, volRatio));
    }

    private static AiguSignals.Signal r2(double[] open, double[] high, double[] low,
                                         double[] close, double[] volume, int n,
                                         double volRatio) {
        boolean downtrend = close[n - 1] < avg(close, n - 60, n - 1)
            && (n < 21 || close[n - 1] < close[n - 21]);
        boolean engulf = bullishEngulfing(open, close, n);
        double lowerShadow = n >= 1 ? lowerShadow(open[n - 1], close[n - 1],
            high[n - 1], low[n - 1]) : 0;
        boolean reversal = engulf || (close[n - 1] > open[n - 1]
            && lowerShadow >= 0.4 && n >= 2 && close[n - 1] > close[n - 2]);
        boolean active = downtrend && reversal && volRatio >= 1.5
            && n >= 2 && close[n - 1] >= open[n - 2];
        if (!active) return AiguSignals.Signal.inactive("非下跌趋势中的放量反包");
        double strength = 55 + Math.min(25, (volRatio - 1.5) * 20)
            + (engulf ? 15 : 5);
        return AiguSignals.Signal.active(strength,
            String.format(Locale.ROOT,
                "多头有效逆击：下跌趋势中放量%.1f倍反包，收盘站上前阴开盘",
                volRatio));
    }

    private static AiguSignals.Signal r3(double[] open, double[] high, double[] low,
                                         double[] close, double[] volume, int n,
                                         double rsi, double volRatio) {
        boolean overbought = rsi >= 70;
        // 超买区的“横盘”看最近 10 日宽度，而不是要求整段无漂移：
        // 主升后的横盘可以是缓坡，range() 的回归漂移门槛会把它排除。
        boolean tight = recentWidthBefore(high, low, close, n, 10) <= 0.05;
        // 缩量看“今天之前”的均量趋势；把今天的大阳量算进去会把回吐日误判成放量。
        boolean dry = ratio(avg(volume, n - 6, n - 2),
            avg(volume, n - 21, n - 2)) <= 0.85;
        boolean shakeout = n >= 2
            && open[n - 1] < close[n - 2] * 0.97
            && close[n - 1] > open[n - 1]
            && close[n - 1] >= close[n - 2] * 0.98
            && volRatio >= 1.2;
        boolean active = overbought && tight && dry && shakeout;
        if (!active) return AiguSignals.Signal.inactive("超买区缩量横盘/低开高走未同时出现");
        return AiguSignals.Signal.active(70,
            "超买区缩量横盘后低开高走放量，空头回吐完成");
    }

    private static AiguSignals.Signal r4(double[] high, double[] low, double[] close,
                                         int n, double volRatio) {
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
        double bestNeck = Double.NaN;
        double bestBreak = 0;
        for (int a = 0; a < mins.size(); a++) {
            int i = mins.get(a);
            for (int b = a + 1; b < mins.size(); b++) {
                int j = mins.get(b);
                if (j - i < 8) continue;
                double b1 = low[i];
                double b2 = low[j];
                if (Math.abs(b2 - b1) / Math.max(b1, 1e-9) > 0.04) continue;
                if (b2 < b1 * 0.97) continue;
                double neckline = 0;
                for (int k = i; k <= j; k++) neckline = Math.max(neckline, high[k]);
                if (close[n - 1] > neckline && volRatio >= 1.5
                    && close[n - 1] / neckline - 1 > bestBreak) {
                    bestNeck = neckline;
                    bestBreak = close[n - 1] / neckline - 1;
                }
            }
        }
        if (Double.isNaN(bestNeck)) {
            return AiguSignals.Signal.inactive("双底/颈线突破/放量未同时满足");
        }
        return AiguSignals.Signal.active(65,
            String.format(Locale.ROOT,
                "双底：颈线%.2f，收盘突破%.1f%%，放量%.1f倍",
                bestNeck, bestBreak * 100, volRatio));
    }

    private static AiguSignals.Signal r5(WaveState wave, AiguSignals.Signal r2) {
        boolean active = wave.clear() && "DOWN".equals(wave.direction())
            && wave.legs() >= 3 && r2.active();
        if (!active) return AiguSignals.Signal.inactive("三浪下跌不清晰或末端无放量逆击");
        return AiguSignals.Signal.active(75,
            "空头三浪衰竭后出现放量逆击，底部反转窗口");
    }

    private static AiguSignals.Signal r6(double[] open, double[] high, double[] low,
                                         double[] close, int n,
                                         int listedDays) {
        if (listedDays < 2 || listedDays > 60) {
            return AiguSignals.Signal.inactive("非次新股区间");
        }
        int start = Math.max(0, n - listedDays);
        if (start >= n - 2) return AiguSignals.Signal.inactive("次新股 K 线不足");
        boolean firstBear = close[start] < open[start]
            && bodyRatio(open[start], close[start], high[start], low[start]) >= 0.5;
        boolean nextEngulf = start + 1 < n
            && close[start + 1] > open[start + 1]
            && close[start + 1] >= open[start]
            && open[start + 1] <= close[start]
            && bodyRatio(open[start + 1], close[start + 1], high[start + 1], low[start + 1]) >= 0.5;
        boolean morningStar = start + 2 < n
            && firstBear
            && bodyRatio(open[start + 1], close[start + 1], high[start + 1], low[start + 1]) <= 0.35
            && close[start + 2] > open[start + 2]
            && close[start + 2] > (open[start] + close[start]) / 2;
        boolean multiVanguard = start + 2 < n
            && close[start] > open[start] && close[start + 1] > open[start + 1]
            && close[start + 2] > open[start + 2]
            && close[start + 2] > close[start + 1] && close[start + 1] > close[start];
        boolean active = firstBear && (nextEngulf || morningStar || multiVanguard);
        if (!active) return AiguSignals.Signal.inactive("次新股首日长阴后的反转组合未出现");
        return AiguSignals.Signal.active(60,
            "次新股首日长阴后的逆击/吞没/晨星组合");
    }

    private static AiguSignals.Signal r7(double[] high, double[] close, double[] volume,
                                         int n, double rsi, double bias20,
                                         double profitRatio, double volTrend) {
        boolean overbought = rsi >= 70 || bias20 >= 0.08;
        boolean newHigh = close[n - 1] >= max(high, Math.max(0, n - 21), n - 2);
        double upVol = 0;
        double downVol = 0;
        int up = 0;
        int down = 0;
        for (int i = Math.max(1, n - 10); i < n; i++) {
            if (close[i] >= close[i - 1]) {
                upVol += volume[i];
                up++;
            } else {
                downVol += volume[i];
                down++;
            }
        }
        // 连续上涨时没有下跌日，不能把 0/0 的 ratio 当成 1（那会把最强的一类
        // 走势误判成“量能不足”）；无下跌日按强放量处理。
        double upDownVol = down == 0
            ? (up > 0 ? 2.0 : 1.0)
            : ratio(upVol / up, downVol / down);
        boolean active = overbought && newHigh && upDownVol >= 1.2
            && (volTrend <= 0.95 || upDownVol >= 1.5) && profitRatio >= 0.55;
        if (!active) return AiguSignals.Signal.inactive("超买区再放量/获利盘条件未同时满足");
        return AiguSignals.Signal.active(70,
            "超买区反复放量消化获利盘后仍创新高，强势延续");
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
                                    double[] volume, int n) {
        RangeState best = null;
        for (int len = RANGE_MIN; len <= Math.min(RANGE_MAX, n); len++) {
            int from = n - len;
            double hi = max(high, from, n - 1);
            double lo = min(low, from, n - 1);
            double mid = (hi + lo) / 2;
            if (mid <= 0) continue;
            double width = (hi - lo) / mid;
            double drift = Math.abs(slope(close, from, n - 1)) * len / mid;
            if (width <= 0.18 && drift <= Math.max(0.03, width * 0.5)) {
                int headEnd = Math.min(n - 1, from + 9);
                int tailFrom = Math.max(from, n - 10);
                double head = avg(volume, from, headEnd);
                double tail = avg(volume, tailFrom, n - 1);
                best = new RangeState(len, width, drift, hi, lo, ratio(tail, head));
            }
        }
        if (best != null) return best;
        int from = Math.max(0, n - RANGE_MIN);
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

    private record WaveState(boolean clear, String direction, int legs) {}

    private static WaveState wave(double[] close, int n) {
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
        if (pivots.size() < 6) return new WaveState(false, "NONE", 0);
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
            if (down) return new WaveState(true, "DOWN", 3);
            if (up) return new WaveState(true, "UP", 3);
        }
        return new WaveState(false, "NONE", 0);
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
