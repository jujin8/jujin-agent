package com.jujin.agent.quant;

import java.util.ArrayDeque;

/**
 * 艾古量价形态三件套的<b>确定性测量</b> — 基座 / 阴出 / 阳现。
 *
 * <p>对应《艾古理论》目录里的核心结构（依据目录与访谈原文的量化转写，见
 * {@code docs/aigu-theory-quant.md}）：
 * <ul>
 *   <li><b>基座</b>（"得横盘者得天下"、上篇第八章「盘整行情与超跌超买技术」）——
 *       长期窄幅整理段 + 量能萎缩；</li>
 *   <li><b>阴出</b>（下篇第二章「缩量深跌后的困境」、第三章「真空反弹概念」、
 *       中篇第八章「空头三浪衰竭。捕捉底部信号」）——基座之后的杀跌腿，
 *       越深越缩量越衰竭越好；</li>
 *   <li><b>阳现</b>（上篇第七章「逆击与多空杀伤力」、中篇第九章「有效放量逆击的威力」、
 *       下篇第十章「量价双向背离空头长阴巨量被歼」）——放量突破并歼灭空头，
 *       且必须发生在阴出<b>之后</b>（时间序约束）。</li>
 * </ul>
 *
 * <p><b>测量顺序是语义的一部分</b>：先定"最近一段下跌腿"（阴出），再在<b>它之前</b>找
 * 窄幅整理段（基座），最后看最近是否出现放量突破（阳现）。若反过来先找基座，
 * 一段 15% 的下跌本身也落在"窄幅带"内，会被并进基座——基座就会吞掉阴出，
 * "基座→阴出"的结构随之消失（这是本类第一版的实测缺陷，已修）。
 *
 * <p>三者各输出 0-100 强度分（与本仓因子口径一致），供门控与排序使用；
 * 门控阈值由回测网格收敛，不在本类写死。
 *
 * <p><b>性能</b>：基座用单调双端队列滑动窗口，O(n) 单遍；阴出/阳现为局部扫描。
 * 回测路径为「每交易日 × 全市场」，故所有循环均为线性，不做二次遍历。
 */
public final class AiguPatternMetrics {

    /** 基座窄幅阈值（段内 (最高-最低)/最低）。 */
    public static final double BASE_WIDTH_MAX = 0.18;
    /** 基座回看窗口（K线数，自下跌腿起点往前）。 */
    public static final int BASE_LOOKBACK = 250;
    /** 阴出腿回看窗口（K线数）。 */
    public static final int BEAR_LOOKBACK = 120;
    /** 阳现回看窗口（涨幅/放量）。 */
    public static final int STRIKE_WINDOW = 30;
    /** 阴出腿的最小跌幅（低于此视为无有效阴出）。 */
    public static final double BEAR_MIN_DEPTH = 0.05;

    private AiguPatternMetrics() {}

    /** 基座结构：下跌腿之前最长的一段窄幅整理。 */
    public record Base(int length, double widthPct, double top, double bottom,
                       double volRatio, int endIndex) {
        public boolean present() { return length >= 20; }
    }

    /** 阴出结构：最近一段杀跌腿。 */
    public record Bear(double depthPct, double volRatio, int legs, boolean exhausted,
                       int peakIndex, int troughIndex) {}

    /** 阳现结构：最近一次有效放量突破。 */
    public record Strike(double gainPct, double volBurst, boolean brokeTop,
                         boolean afterBear, double breakPct, int troughIndex) {}

    /** 三件套的合成结果。 */
    public record Structure(Base base, Bear bear, Strike strike) {}

    /**
     * 回调结构：近 20 日的<b>缩量回调腿</b>（现行逆击分里这只是可选加分项，
     * "强势股回调续涨"要求它<b>必须存在</b>）。
     *
     * @param depthPct 回调幅度（正数 = 跌了多少）
     * @param volRatio 回调段后半段均量 / 前半段均量（越小于 1 越缩量）
     * @param holdPct  回调低点在 250 日区间中的位置（越高 = 浅回调、不破位）
     */
    public record Pullback(double depthPct, double volRatio, double holdPct) {}

    /**
     * 缩量回调腿 — 把逆击分的"回调部分"单独量化（供"强势回调续涨"门控作必要条件）。
     *
     * <p>口径与 {@code counterStrikeIntensity} 的回调段一致：段 = [n-20, n-5]，
     * 缩量比较 = 段后半段均量 / 段前半段均量；另加一条"不破位"——回调低点
     * 不应跌到 250 日区间的下半部（深破位是"弱势股下跌"，不是"强势股回调"）。
     */
    public static Pullback pullback(double[] close, double[] vol, int n) {
        if (n < 20) {
            return new Pullback(0, 1, 0);
        }
        double start = close[n - 20];
        double end = close[n - 5];
        double depth = start > 0 ? (start - end) / start : 0;   // 正数 = 跌了
        int segFrom = n - 20;
        int mid = n - 13;
        double volEarly = avg(vol, segFrom, mid);
        double volLate = avg(vol, mid + 1, n - 5);
        double ratio = volEarly > 0 ? volLate / volEarly : 1;
        int from = Math.max(0, n - 250);
        double lo = Double.MAX_VALUE;
        double hi = -1;
        for (int i = from; i < n; i++) {
            lo = Math.min(lo, close[i]);
            hi = Math.max(hi, close[i]);
        }
        double hold = hi > lo ? (end - lo) / (hi - lo) : 0.5;
        return new Pullback(depth, ratio, hold);
    }

    /** 回调质量分：深度 + 缩量 + 不破位（0-100）。 */
    public static double pullbackScore(Pullback p) {
        double depthScore = p.depthPct() >= 0.12 ? 35 : p.depthPct() >= 0.08 ? 28
            : p.depthPct() >= 0.05 ? 20 : p.depthPct() >= 0.02 ? 10
            : p.depthPct() >= -0.02 ? 4 : 0;
        double volScore = p.volRatio() <= 0.60 ? 35 : p.volRatio() <= 0.75 ? 26
            : p.volRatio() <= 0.90 ? 14 : 0;
        double holdScore = p.holdPct() >= 0.50 ? 30 : p.holdPct() >= 0.35 ? 20 : 8;
        return clamp(depthScore + volScore + holdScore);
    }

    /**
     * 一次算完三件套（顺序即语义：阴出 → 基座 → 阳现）。
     */
    public static Structure structure(double[] close, double[] high, double[] low,
                                      double[] vol, int n) {
        // ① 阴出腿：近 BEAR_LOOKBACK 根内的最高点 → 其后最低点
        int bearFrom = Math.max(0, n - BEAR_LOOKBACK);
        // 峰值搜索排除最近 STRIKE_WINDOW 根（那里是阳现，不是下跌腿的起点）
        int peakEnd = Math.max(bearFrom, n - STRIKE_WINDOW - 1);
        int peakIdx = bearFrom;
        for (int i = bearFrom; i <= peakEnd; i++) {
            // >= 而非 >：等高时取<b>最后</b>一个（基座顶通常在下跌腿起点附近，
            // 取最早会把基座截短——实测基座长度从 119 根掉到 42 根）。
            if (high[i] >= high[peakIdx]) peakIdx = i;
        }
        int troughIdx = peakIdx;
        for (int i = peakIdx; i < n; i++) {
            if (low[i] < low[troughIdx]) troughIdx = i;
        }
        double peak = high[peakIdx];
        double trough = low[troughIdx];
        double depth = peak > 0 ? (peak - trough) / peak : 0;
        int preFrom = Math.max(0, peakIdx - 60);
        double volDuring = avg(vol, peakIdx, troughIdx);
        double volBefore = avg(vol, preFrom, peakIdx);
        double volRatio = volBefore > 0 ? volDuring / volBefore : 1;
        int legs = downLegs(close, peakIdx, troughIdx);
        // 衰竭：杀跌腿<b>末段</b>量能相对<b>首段</b>枯竭（"空头三浪衰竭"），
        // 用腿内前后 1/3 对比——用谷底邻域会被阳现段的高量污染。
        int legLen = Math.max(1, troughIdx - peakIdx);
        int third = Math.max(2, legLen / 3);
        double volEarly = avg(vol, peakIdx, Math.min(troughIdx, peakIdx + third));
        double volLate = avg(vol, Math.max(peakIdx, troughIdx - third), troughIdx);
        boolean volExhausted = volEarly > 0 && volLate <= volEarly * 0.85;
        boolean longLowerShadow = troughIdx < n && close[troughIdx] > 0 && low[troughIdx] > 0
            && (close[troughIdx] - low[troughIdx]) / close[troughIdx] > 0.02;
        var bear = new Bear(depth, volRatio, legs, volExhausted || longLowerShadow, peakIdx, troughIdx);

        // ② 基座：只在阴出腿<b>之前</b>找（否则下跌本身会被并进窄幅带）
        var base = base(close, high, low, vol, n, peakIdx);

        // ③ 阳现：最近一段放量突破（参照位优先用基座上沿）
        int winFrom = Math.max(0, n - STRIKE_WINDOW);
        int stTrough = winFrom;
        for (int i = winFrom; i < n; i++) {
            if (low[i] < low[stTrough]) stTrough = i;
        }
        double gain = low[stTrough] > 0 ? (close[n - 1] - low[stTrough]) / low[stTrough] : 0;
        // 有效放量的口径：<b>谷底之后的上攻量</b> vs <b>下跌段的杀跌量</b>。
        // （不能用"最近5日 vs 前20日"——那个窗口与突破段自身重叠，比值恒低。）
        double volAdvance = avg(vol, Math.min(n - 1, stTrough + 1), n - 1);
        double volSell = avg(vol, Math.max(0, stTrough - 19), stTrough);
        double volBurst = volSell > 0 ? volAdvance / volSell : 1;
        double ref;
        // 参照位用基座上沿的前提：基座够长（≥40 根）才算真整理段；
        // 否则回落 20 日高点（缓慢单边漂移的"窄幅段"不算基座）。
        if (base.present() && base.length() >= 40 && base.endIndex() < stTrough) {
            ref = base.top();
        } else {
            ref = 0;
            for (int i = Math.max(0, n - 20); i < n; i++) {
                if (high[i] > ref) ref = high[i];
            }
        }
        boolean broke = ref > 0 && close[n - 1] > ref;
        double breakPct = ref > 0 ? (close[n - 1] - ref) / ref : 0;
        boolean afterBear = stTrough >= bear.troughIndex();
        var strike = new Strike(gain, volBurst, broke, afterBear, breakPct, stTrough);

        return new Structure(base, bear, strike);
    }

    /**
     * 基座 — 结束于 {@code limitBefore}（阴出腿起点）的<b>最长</b>横盘段。
     *
     * <p>判据两条：① 段内振幅 ≤ {@link #BASE_WIDTH_MAX}；② <b>不漂移</b>——段内
     * <b>回归斜率</b>折算的总漂移 ≤ 振幅的一半（端点净变动不能用：三角振荡的端点差
     * 可达整个波段宽度；回归斜率对振荡≈0、对单边≈漂移率，正是要区分的）。
     *
     * <p>实现：从段尾向左增量扩展（O(n)），保留最长的合格段。两条件不单调
     * （窗口变长时漂移比可能重新变小），故不能用经典收缩式滑动窗口。
     *
     * @param limitBefore 基座允许结束的最晚下标（= 阴出腿的起点）
     */
    public static Base base(double[] close, double[] high, double[] low, double[] vol,
                            int n, int limitBefore) {
        int end = Math.max(0, Math.min(limitBefore, n - 1));
        int from = Math.max(0, end - BASE_LOOKBACK);
        double maxHigh = -1;
        double minLow = Double.MAX_VALUE;
        double sumX = 0;
        double sumY = 0;
        double sumXY = 0;
        double sumXX = 0;
        Base best = null;
        for (int i = end; i >= from; i--) {
            maxHigh = Math.max(maxHigh, high[i]);
            minLow = Math.min(minLow, low[i]);
            sumX += i;
            sumY += close[i];
            sumXY += (double) i * close[i];
            sumXX += (double) i * i;
            int cnt = end - i + 1;
            double width = minLow > 0 ? (maxHigh - minLow) / minLow : 1;
            double den = cnt * sumXX - sumX * sumX;
            double slope = Math.abs(den) > 1e-9 ? (cnt * sumXY - sumX * sumY) / den : 0;
            double drift = Math.abs(slope) * cnt / (close[i] > 0 ? close[i] : 1);
            if (width > BASE_WIDTH_MAX || drift > width * 0.5) {
                continue;   // 不合格 → 继续向左扩展（更长段可能重新合格）
            }
            // 段首/段尾各取至多 10 根的均量（直接循环，避免为每次调用分配前缀和数组：
            // 回测路径是「每交易日 × 全市场」≈ 480 万次调用，分配会拖垮 GC）
            int headEnd = Math.min(end, i + 9);
            double headVol = avg(vol, i, headEnd);
            int tailFrom = Math.max(i, end - 9);
            double tailVol = avg(vol, tailFrom, end);
            double volRatio = headVol > 0 ? tailVol / headVol : 1;
            best = new Base(cnt, width, maxHigh, minLow, volRatio, end);
        }
        return best != null ? best : new Base(0, 1, 0, 0, 1, from);
    }

    // ── 打分（0-100）───────────────────────────────────────────

    /** 基座强度：长度 + 窄幅 + 量能萎缩。 */
    public static double baseScore(Base b) {
        if (!b.present()) return 0;
        double lenScore = b.length() >= 120 ? 40 : b.length() >= 90 ? 32
            : b.length() >= 60 ? 24 : b.length() >= 40 ? 14 : 0;
        double widthScore = b.widthPct() <= 0.10 ? 30 : b.widthPct() <= 0.14 ? 22
            : b.widthPct() <= 0.18 ? 12 : 0;
        double volScore = b.volRatio() <= 0.60 ? 30 : b.volRatio() <= 0.80 ? 22
            : b.volRatio() <= 1.00 ? 12 : 0;
        return clamp(lenScore + widthScore + volScore);
    }

    /** 阴出强度：深度 + 缩量 + 衰竭。 */
    public static double bearScore(Bear x) {
        double depthScore = x.depthPct() >= 0.25 ? 35 : x.depthPct() >= 0.18 ? 28
            : x.depthPct() >= 0.12 ? 20 : x.depthPct() >= 0.08 ? 12 : 0;
        double volScore = x.volRatio() <= 0.50 ? 35 : x.volRatio() <= 0.70 ? 26
            : x.volRatio() <= 0.90 ? 14 : 0;
        double exhScore = x.exhausted() ? 30 : 10;
        return clamp(depthScore + volScore + exhScore);
    }

    /** 阳现强度：涨幅 + 量比 + 突破 + 时间序。 */
    public static double strikeScore(Strike s) {
        double gainScore = s.gainPct() >= 0.15 ? 30 : s.gainPct() >= 0.08 ? 24
            : s.gainPct() >= 0.04 ? 16 : s.gainPct() >= 0.02 ? 8 : 0;
        double volScore = s.volBurst() >= 3.0 ? 30 : s.volBurst() >= 2.0 ? 24
            : s.volBurst() >= 1.5 ? 16 : s.volBurst() >= 1.2 ? 8 : 0;
        double breakScore = s.brokeTop() ? (s.breakPct() >= 0.03 ? 25 : 18) : 0;
        double seqScore = s.afterBear() ? 15 : 0;
        return clamp(gainScore + volScore + breakScore + seqScore);
    }

    // ── 工具 ──────────────────────────────────────────────────

    private static double volumeRatio(double[] vol, int from, int to) {
        if (from > to) return 1;
        double tail = avg(vol, Math.max(from, to - 9), to);
        double head = avg(vol, from, Math.min(to, from + 9));
        return head > 0 ? tail / head : 1;
    }

    private static double avg(double[] a, int from, int to) {
        if (from < 0) from = 0;
        if (to >= a.length) to = a.length - 1;
        if (from > to) return 0;
        double s = 0;
        for (int i = from; i <= to; i++) s += a[i];
        return s / (to - from + 1);
    }

    /** 下跌浪数（锯齿计数：同向连续跌幅合并为一段，幅度阈值 2%）。 */
    private static int downLegs(double[] close, int from, int to) {
        int legs = 0;
        boolean inLeg = false;
        double lastPivot = from > 0 ? close[from - 1] : close[from];
        for (int i = from; i <= to && i < close.length; i++) {
            double c = close[i];
            if (!inLeg && c < lastPivot * 0.98) {
                inLeg = true;
                legs++;
            }
            if (inLeg && c > lastPivot) inLeg = false;
            lastPivot = c;
        }
        return legs;
    }

    private static double clamp(double v) {
        return v < 0 ? 0 : Math.min(v, 100);
    }

    /** 调试用：把三件套拼成可读文本（供诊断输出）。 */
    public static String describe(Structure st) {
        var b = st.base();
        var x = st.bear();
        var s = st.strike();
        return String.format(
            "基座 %d根/振幅%.1f%%/量比%.2f | 阴出 深度%.1f%%/量比%.2f/浪%d/%s | 阳现 涨%.1f%%/量比%.2f/%s%s",
            b.length(), b.widthPct() * 100, b.volRatio(),
            x.depthPct() * 100, x.volRatio(), x.legs(),
            x.exhausted() ? "衰竭" : "未衰竭",
            s.gainPct() * 100, s.volBurst(),
            s.brokeTop() ? "破位" : "未破位",
            s.afterBear() ? "/序位正确" : "/序位缺");
    }
}
