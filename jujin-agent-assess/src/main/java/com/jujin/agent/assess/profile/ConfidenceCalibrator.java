package com.jujin.agent.assess.profile;

import com.jujin.agent.storage.port.DecisionHistoryPort.DecisionRecord;

import java.util.ArrayList;
import java.util.List;

/**
 * 用**回填收益**校准 PM 报出的置信度。
 *
 * <h2>问题</h2>
 * PM 每轮都给一个 confidence（0.8 = "我有八成把握"），但那是个自评。
 * 对完账才发现它 0.8 的那些判断只对了五成 —— 这个数字就一直虚高着，
 * 而下游（仓位、提醒、界面上的"高置信"标签）都在当真用。
 *
 * <h2>做法：可靠性分桶 + 向桶内实际命中率收缩</h2>
 * 1. 按**原始置信度**分桶（0.5–0.6 / 0.6–0.7 / …），统计每桶的方向命中率；
 * 2. 校准值 = {@code w × 桶内命中率 + (1−w) × 原始值}，其中 {@code w = 桶样本数 / 5}。
 *
 * <p>为什么不是"整体减一个偏移"：整体平移**不改变排序**，按阈值筛出来的子集一模一样，
 * 等于什么都没校准。分桶才能纠正"越自信越离谱"这种非单调偏差。
 *
 * <h2>三条安全阀</h2>
 * <ul>
 *   <li><b>样本不足直接原样返回</b>（全局 &lt; {@link #MIN_SAMPLES}）——
 *       拿 3 条数据校准，比不校准更危险；</li>
 *   <li><b>桶内样本少就向原始值收缩</b>（{@code w} 与桶样本成正比）；
 *       一个桶只有 1 条命中率不是 0% 就是 100%，要么别信，要么就当没校准；</li>
 *   <li><b>只校准方向性判断</b>：HOLD 没有可证伪方向，它的"置信度"不参与统计
 *       （否则"我看不清所以不动"会污染曲线）。</li>
 * </ul>
 *
 * <p>它是**纯函数**：不改账本、不改历史记录，只在读取时给出校准视图。
 * 账本里的 confidence 是"当时说了什么"，那是事实，不该被事后改写。
 */
public final class ConfidenceCalibrator {

    /** 全局样本下限：低于它原样返回。 */
    public static final int MIN_SAMPLES = 10;
    /** 桶内样本达到这个数才完全采信桶内命中率。 */
    public static final int FULL_TRUST_SAMPLES = 5;
    /** 分桶边界（含下不含上），0.5 以下并进第一桶。 */
    private static final double[] EDGES = {0.0, 0.5, 0.6, 0.7, 0.8, 0.9, 1.01};

    private ConfidenceCalibrator() { }

    /** 一个桶：置信区间与它的实际表现。 */
    public record Bucket(double low, double high, int samples, int hits) {
        public double hitRate() {
            return samples == 0 ? 0 : (double) hits / samples;
        }

        public String label() {
            return String.format("%.1f–%.1f", low, Math.min(high, 1.0));
        }
    }

    /**
     * 拟合结果。
     *
     * @param samples    参与校准的方向性样本数
     * @param buckets    各桶的实际表现（给人看的可靠性表）
     * @param applicable 是否真的生效（样本不足 = false，此时 {@link #calibrate} 原样返回）
     * @param verdict    一句话说明
     */
    public record Calibration(int samples, List<Bucket> buckets, boolean applicable,
                              String verdict) {

        /** 校准一个原始置信度。 */
        public double calibrate(double raw) {
            if (!applicable) return raw;
            var b = bucketOf(buckets, raw);
            if (b == null || b.samples() == 0) return raw;
            double w = Math.min(1.0, (double) b.samples() / FULL_TRUST_SAMPLES);
            double blended = w * b.hitRate() + (1 - w) * raw;
            // 校准值仍落在 [0,1]，且不对单一桶做过头（±0.25 以内）
            double shift = Math.max(-0.25, Math.min(0.25, blended - raw));
            return Math.max(0.0, Math.min(1.0, raw + shift));
        }
    }

    /**
     * **校准效果**与**样本外验证** —— 两个纯函数，产出给 PM 接口直接展示。
     *
     * <p>为什么放在这里而不是 {@code PmProfile}：它们只依赖"记录 + 校准表"，
     * 与"去哪读账本"无关；放在一起才能就近复用同一个 {@code hit}/{@code direction}，
     * 不至于出现两份"方向命中"的判断（那正是本类上一版的真实缺陷）。
     */

    public record SelectionComparison(double threshold, int rawSelected, Double rawHitRate,
                                    int calibratedSelected, Double calibratedHitRate,
                                    String verdict) { }

    public static SelectionComparison effect(List<DecisionRecord> records,
                                           Calibration calibration,
                                           double threshold) {
        int rawN = 0, rawHits = 0, calN = 0, calHits = 0;
        for (var d : records) {
            if (!d.backfilled() || d.confidence() == null) continue;
            if (direction(d.decision()) == 0) continue;
            boolean hit = direction(d.decision()) > 0
                ? d.retAtHorizon() > 0 : d.retAtHorizon() < 0;
            if (d.confidence() >= threshold) {
                rawN++;
                if (hit) rawHits++;
            }
            if (calibration.calibrate(d.confidence()) >= threshold) {
                calN++;
                if (hit) calHits++;
            }
        }
        // **一条都没选出时给 null，不给 0%**：0% 会被读成"选出来的全错了"，
        // 而实际是"什么都没选" —— 这两种情况必须分清
        Double rawRate = rawN == 0 ? null : (double) rawHits / rawN;
        Double calRate = calN == 0 ? null : (double) calHits / calN;
        String verdict;
        if (rawN == 0 && calN == 0) {
            verdict = "没有置信度 ≥ " + threshold + " 的已回填判断，谈不上筛选效果";
        } else if (!calibration.applicable()) {
            verdict = "样本不足，未做校准 —— 两组数字相同是预期的";
        } else {
            verdict = "按原始分筛出 " + rawN + " 条（" + rate(rawRate) + "），按校准分筛出 "
                + calN + " 条（" + rate(calRate) + "）";
        }
        return new SelectionComparison(threshold, rawN, rawRate, calN, calRate, verdict);
    }

    /**
     * **样本外**评估：用较早的那部分拟合校准，再看它在较晚的那部分上是否还成立。
     *
     * <p>为什么必须有这个：把每个桶映射成它自己的命中率、再用这个分去筛同一批数据，
     * 好结果是**算出来的**（几乎是恒等式）。样本内的数字再漂亮也不构成证据 ——
     * 只有"用过去校准、在后来兑现"才算。这条如果不好看，就该老实承认校准还没到位。
     *
     * @param trainRatio 前多少比例（按日期升序）用作训练（默认 0.6）
     */
    public static SelectionComparison outOfSample(List<DecisionRecord> records, double threshold,
                                                double trainRatio) {
        var sorted = new java.util.ArrayList<>(records == null ? List.<DecisionRecord>of() : records);
        sorted.sort(java.util.Comparator.comparing(DecisionRecord::asOf,
            java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())));
        int split = (int) Math.round(sorted.size() * Math.max(0.1, Math.min(0.9, trainRatio)));
        if (sorted.size() < 4 || split <= 0 || split >= sorted.size()) {
            return new SelectionComparison(threshold, 0, null, 0, null,
                "样本太少，无法做样本外评估（需要至少 4 条，训练/验证各 2 条）");
        }
        var train = sorted.subList(0, split);
        var test = sorted.subList(split, sorted.size());
        var cal = ConfidenceCalibrator.fit(train);
        var e = effect(test, cal, threshold);
        String note = cal.applicable()
            ? "样本外（用前 " + split + " 条校准、后 " + test.size() + " 条验证）：" + e.verdict()
            : "训练段只有 " + split + " 条，不足以校准，样本外验证不成立";
        return new SelectionComparison(e.threshold(), e.rawSelected(), e.rawHitRate(),
            e.calibratedSelected(), e.calibratedHitRate(), note);
    }

    private static String rate(Double v) {
        return v == null ? "无样本" : "胜率 " + Math.round(v * 100) + "%";
    }

    /** 用历史决策拟合。 */
    public static Calibration fit(List<DecisionRecord> records) {
        var samples = new ArrayList<DecisionRecord>();
        if (records != null) {
            for (var d : records) {
                if (!d.backfilled()) continue;            // 未回填的没有"对不对"
                if (direction(d.decision()) == 0) continue; // HOLD 不参与
                if (d.confidence() == null) continue;     // 没报置信度就无从校准
                samples.add(d);
            }
        }
        var buckets = new ArrayList<Bucket>();
        for (int i = 0; i < EDGES.length - 1; i++) {
            double low = EDGES[i];
            double high = EDGES[i + 1];
            int n = 0;
            int hits = 0;
            for (var d : samples) {
                double c = d.confidence();
                if (c >= low && c < high) {
                    n++;
                    if (hit(d)) hits++;
                }
            }
            buckets.add(new Bucket(low, high, n, hits));
        }
        boolean applicable = samples.size() >= MIN_SAMPLES;
        return new Calibration(samples.size(), List.copyOf(buckets), applicable,
            verdict(samples.size(), buckets, applicable));
    }

    private static Bucket bucketOf(List<Bucket> buckets, double raw) {
        for (var b : buckets) if (raw >= b.low() && raw < b.high()) return b;
        return null;
    }

    private static boolean hit(DecisionRecord d) {
        return com.jujin.agent.storage.port.DecisionDirection.hit(d.decision(), d.retAtHorizon());
    }

    /** 方向判定只有一份实现（见 {@link com.jujin.agent.storage.port.DecisionDirection}）。 */
    static int direction(String decision) {
        return com.jujin.agent.storage.port.DecisionDirection.of(decision);
    }

    /** 人话总结：说清"能不能校准、校准在纠什么"。 */
    private static String verdict(int samples, List<Bucket> buckets, boolean applicable) {
        if (samples == 0) return "还没有可校准的判断（未回填或全是 HOLD）";
        if (!applicable) {
            return "只有 " + samples + " 条方向性样本（低于 " + MIN_SAMPLES
                + " 条）—— 暂不校准，原样展示";
        }
        // 找"最自信但也最不准"的桶：这是校准真正要纠的地方
        Bucket worst = null;
        for (var b : buckets) {
            if (b.samples() < 2) continue;
            if (worst == null || b.hitRate() < worst.hitRate()) worst = b;
        }
        if (worst == null) return samples + " 条样本已用于校准";
        return samples + " 条样本已用于校准；最弱的一档是置信 " + worst.label()
            + "（" + worst.samples() + " 条里对 " + worst.hits() + " 条，"
            + Math.round(worst.hitRate() * 100) + "%）—— 这一档会被下调";
    }
}
