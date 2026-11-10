package com.jujin.agent.analyst.core;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 辩论**收敛度**测量 —— 回答"这 6 个辩论节点是在产生分歧，还是在烧钱"。
 *
 * <p><b>为什么必须测</b>：一场 full 诊断里辩论是 `bull_0→bear_0→bull_1→bear_1→bull_2→bear_2`
 * 六个串行 LLM 调用。如果多方与空方的论据高度重合（文本相似度很高），
 * 那"辩论"并没有产出新信息，只是把同一段话写了两遍 —— 却付了六次调用的钱和时间。
 *
 * <p><b>两个指标</b>：
 * <ol>
 *   <li>{@code bullBearSim} —— 同一轮的多空论据相似度。**越高越说明没分歧**</li>
 *   <li>{@code roundDriftSim} —— 第 N 轮与第 N-1 轮同侧的相似度。**越高越说明多轮无用**</li>
 * </ol>
 *
 * <p>用**中文字符二元组 Jaccard**：无依赖、对中文有效、对措辞变化敏感但不受句序影响。
 * 它不是"语义相似度"，但足够回答"两段话是不是在讲同一件事"。
 */
public final class DebateConvergence {

    /**
     * 一轮辩论的测量。
     *
     * @param bullBearSim   本轮多空论据相似度（0–1；-1 = 数据不足）
     * @param roundDriftSim 与上一轮同侧的相似度（0–1；-1 = 首轮无对比）
     */
    public record Round(String code, int round, double bullBearSim, double roundDriftSim,
                        String kind) {
        /** 多空辩论（bull/bear × N 轮）。 */
        public static final String KIND_DEBATE = "debate";
        /** 风险辩论（aggressive/conservative/neutral × N 轮）。 */
        public static final String KIND_RISK = "risk";
    }

    /** 一次诊断的汇总。 */
    public record Summary(int rounds, double avgBullBearSim, double avgRoundDriftSim,
                          List<Round> detail) {
        /** 按 kind 过滤后的平均（-1 = 无样本）。 */
        public double avgOf(String kind, boolean drift) {
            var v = detail.stream().filter(r -> kind.equals(r.kind()))
                .mapToDouble(drift ? Round::roundDriftSim : Round::bullBearSim)
                .filter(x -> x >= 0);
            return v.average().orElse(-1);
        }
    }

    private static final List<Round> RECENT = new CopyOnWriteArrayList<>();
    private static final int MAX_KEEP = 200;
    private static final Map<String, Round> LAST = new ConcurrentHashMap<>();

    private DebateConvergence() {}

    /** 记一轮（同 code+round 覆盖，重跑幂等）。 */
    /**
     * 风险辩论一轮（三视角）—— 记"三视角之间的最大相似度"与"轮间漂移"。
     *
     * <p>风险辩论是 `aggressive/conservative/neutral` 三视角 × 2 轮。
     * 如果三视角的论据两两高度相似，那"三视角"就是装饰 —— 压缩轮次/视角都比留着划算。
     *
     * @param maxPairSim 三视角两两相似度的最大值（越高越说明视角没区分度）
     */
    public static void recordRisk(String code, int round, String agg, String con, String neu,
                                  String[] prev) {
        double a1 = similarity(agg, con);
        double a2 = similarity(agg, neu);
        double a3 = similarity(con, neu);
        double maxPair = maxPair(a1, a2, a3);
        double drift = -1;
        if (prev != null && prev.length == 3) {
            drift = maxPair(similarity(agg, prev[0]), similarity(con, prev[1]),
    similarity(neu, prev[2]));
        }
        var r = new Round(code == null ? "" : code, round, maxPair, drift, Round.KIND_RISK);
        String key = "risk:" + r.code() + "#" + round;
        var old = LAST.put(key, r);
        if (old != null) RECENT.remove(old);
        RECENT.add(r);
        while (RECENT.size() > MAX_KEEP) RECENT.remove(0);
    }

    private static double maxPair(double... v) {
        double m = -1;
        for (double x : v) if (x > m) m = x;
        return m;
    }

    public static void record(String code, int round, String bullArg, String bearArg,
                              String bullPrev, String bearPrev) {
        double bb = similarity(bullArg, bearArg);
        double drift;
        if (bullPrev == null || bearPrev == null) {
            drift = -1;
        } else {
            // 两侧都取与上一轮的相似度，再取高的那个：
            // "至少有一方在原地不动" 就说明这一轮没推进
            drift = Math.max(similarity(bullArg, bullPrev), similarity(bearArg, bearPrev));
        }
        var r = new Round(code == null ? "" : code, round, bb, drift, Round.KIND_DEBATE);
        String key = r.code() + "#" + round;
        var prev = LAST.put(key, r);
        if (prev != null) RECENT.remove(prev);
        RECENT.add(r);
        while (RECENT.size() > MAX_KEEP) RECENT.remove(0);
    }

    public static Summary snapshot() {
        var all = List.copyOf(RECENT);
        if (all.isEmpty()) return new Summary(0, -1, -1, List.of());
        var bb = all.stream().filter(r -> r.bullBearSim() >= 0)
            .mapToDouble(Round::bullBearSim).average().orElse(-1);
        var dr = all.stream().filter(r -> r.roundDriftSim() >= 0)
            .mapToDouble(Round::roundDriftSim).average().orElse(-1);
        return new Summary(all.size(), bb, dr, all);
    }

    public static void reset() {
        RECENT.clear();
        LAST.clear();
    }

    // ── 相似度 ──────────────────────────────────────────────

    /**
     * 中文字符二元组 Jaccard（0–1）。
     *
     * <p>任一侧为空 → -1（表示"没数据"，不是"完全不像"）。
     */
    public static double similarity(String a, String b) {
        var sa = bigrams(a);
        var sb = bigrams(b);
        if (sa.isEmpty() || sb.isEmpty()) return -1;
        var inter = new HashSet<>(sa);
        inter.retainAll(sb);
        var union = new HashSet<>(sa);
        union.addAll(sb);
        return union.isEmpty() ? -1 : (double) inter.size() / union.size();
    }

    private static Set<String> bigrams(String s) {
        var out = new LinkedHashSet<String>();
        if (s == null) return out;
        String t = s.replaceAll("\\s+", "");
        for (int i = 0; i + 1 < t.length(); i++) {
            out.add(t.substring(i, i + 2));
        }
        return out;
    }
}
