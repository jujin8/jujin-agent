package com.jujin.agent.assess.core;

/**
 * 一次诊断作为**决策样本**的质量等级。
 *
 * <p>账本要回答"准不准"，前提是进入统计的样本确实做了判断：
 * 分析师全部失败、数据不足早停、或只有部分维度可用时，HOLD 不是"看空/看不清"，
 * 而是"没资格判断"。把这些样本混进胜率会系统性稀释结果。
 *
 * <ul>
 *   <li>{@code OK}：有效分析师覆盖齐全，未降级；</li>
 *   <li>{@code PARTIAL}：有有效分析师，但覆盖不足；可进统计但标注；</li>
 *   <li>{@code DEGRADED}：显式降级/早停；不进胜率；</li>
 *   <li>{@code FAILED}：0 位有效分析师或结果本身失败；不进胜率；</li>
 *   <li>{@code UNKNOWN}：历史遗留，没有质量信息；默认不进统计。</li>
 * </ul>
 */
public record DecisionQuality(String quality, int coverage, String reason) {

    public static final int EXPECTED_ANALYSTS = 7;
    public static final String OK = "OK";
    public static final String PARTIAL = "PARTIAL";
    public static final String DEGRADED = "DEGRADED";
    public static final String FAILED = "FAILED";
    public static final String UNKNOWN = "UNKNOWN";

    public static DecisionQuality of(DiagnosisResult result) {
        if (result == null) return new DecisionQuality(FAILED, 0, "结果为 null");
        int coverage = 0;
        if (result.analystReports() != null) {
            for (var r : result.analystReports()) {
                if (r == null || r.confidence() <= 0) continue;
                if (r.summary() == null || r.summary().isBlank()) continue;
                coverage++;
            }
        }
        if (coverage == 0) {
            String reason = result.degradedReason() != null && !result.degradedReason().isBlank()
                ? result.degradedReason() : "0 位分析师产出有效结论";
            return new DecisionQuality(FAILED, 0, truncate(reason));
        }
        if (result.degraded()) {
            String reason = result.degradedReason() != null && !result.degradedReason().isBlank()
                ? result.degradedReason() : "诊断显式降级";
            return new DecisionQuality(DEGRADED, coverage, truncate(reason));
        }
        if (coverage < EXPECTED_ANALYSTS) {
            return new DecisionQuality(PARTIAL, coverage,
                "仅 " + coverage + "/" + EXPECTED_ANALYSTS + " 位分析师有效");
        }
        return new DecisionQuality(OK, coverage, "");
    }

    public static boolean usable(String quality) {
        return OK.equals(quality) || PARTIAL.equals(quality);
    }

    private static String truncate(String s) {
        if (s == null) return "";
        return s.length() <= 500 ? s : s.substring(0, 500);
    }
}
