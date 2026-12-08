package com.jujin.agent.http.dto;

import java.util.List;
import java.util.Map;

/**
 * `GET /api/pm/{style}` —— 一个 PM 的履历（身份 + 判断史 + 校准 + 口径说明）。
 *
 * <p>口径必须随数据一起返回（`notes`）：未回填的不进胜率、方向样本不足不给百分比。
 * 这几个数字被用来判断"准不准"，只把 3 条样本的 100% 摆出去就是误导。
 *
 * <p>`calibrationEffect` 是**样本内**（同一批数据拟合又评估），几乎必然好看；
 * `calibrationOutOfSample` 才是证据 —— 两者字段相同，语义不同，所以分成两个字段而不是一个。
 */
public final class PmViews {

    private PmViews() {}

    public record Dossier(String account, String source, Profile profile,
                          List<TimelineRow> timeline, Calibration calibration,
                          SelectionComparison calibrationOutOfSample,
                          SelectionComparison calibrationEffect,
                          Summary summary, List<String> notes) {}

    /** PM 是谁：身份、信念、决策框架、风险边界。 */
    public record Profile(String id, String label, String patron, String coreBelief,
                          String decisionFrame, String adviceStyle, Risk risk, String horizon) {}

    public record Risk(int maxPositionPct, int maxDrawdownPct, int stopLossTolerancePct) {}

    /**
     * 判断史的一行。
     *
     * <p>`calibratedConfidence` 是**读取时的视图**；`confidence` 是当时的事实。
     * 没有自评置信度（null/≤0）就没有"校准后"可言。
     */
    public record TimelineRow(String asOf, String ticker, String market, String decision,
                              int position, Double confidence, Double calibratedConfidence,
                              String strategy, String quality, Integer coverage,
                              Integer horizonDays, Double retAtHorizon, Double excessAtHorizon,
                              Double mae, boolean backfilled) {}

    /** 置信度校准：是否可用、样本数、结论、可靠性桶（只含样本 > 0 的桶）。 */
    public record Calibration(boolean applicable, int samples, String verdict,
                              List<Bucket> reliability) {}

    /** 一个置信度区间桶。 */
    public record Bucket(String range, int samples, int hits, double hitRate) {}

    /** 按校准分筛选的效果（样本内 / 样本外共用）。 */
    public record SelectionComparison(double threshold, int rawSelected, Double rawHitRate,
                                      int calibratedSelected, Double calibratedHitRate,
                                      String verdict) {}

    /** 判断史统计。 */
    public record Summary(int total, int backfilled, int excluded,
                          Map<String, Integer> qualityCounts, int unknownConfidence,
                          Map<String, Integer> byAction,
                          Double avgReturn, Double hitRate, String verdict) {}
}
