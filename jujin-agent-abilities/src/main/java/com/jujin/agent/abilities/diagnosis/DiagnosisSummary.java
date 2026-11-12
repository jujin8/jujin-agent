package com.jujin.agent.abilities.diagnosis;

import com.jujin.agent.assess.core.DiagnosisResult;

import java.util.List;

/**
 * 诊断结果的**展示口径** —— 工具输出与 run 摘要共用一份。
 *
 * <p>2026-11-11 从 {@link DiagnosisAbility} 里抽出来：run 这条路（提交即返回、稍后取结果）
 * 与工具那条路（同步等待）最终要给用户看的是同一个东西。两处各写一遍格式化，
 * 迟早会出现"工具说 A、run 结果说 B"——本项目在指标计算与 Schema 上都吃过这种漂移。
 *
 * <p>口径：只给决策需要的信息（决策/置信度/仓位/理由/风险/退出），**不贴全文**；
 * 全文在诊断报告里。
 */
public final class DiagnosisSummary {

    private DiagnosisSummary() {}

    /**
     * 分析师覆盖度：7 位里几位产出了有效结论。
     *
     * <p>与 {@code QualityGuard} 的硬检查同口径：失败哨兵文本（"XX分析暂不可用"）
     * 且长度明显低于有效报告，才算无效。只传 {@code total=0} 表示结果里没有覆盖信息
     * （测试/旧数据），调用方不要据此判 PARTIAL。
     */
    public record Coverage(int valid, int total) {
        public boolean incomplete() {
            return total > 0 && valid < total;
        }
    }

    private static final List<String> FAILURE_MARKERS = List.of(
        "无法获取", "I cannot retrieve", "I don't have access",
        "unable to fetch", "工具调用失败", "无分析", "分析失败", "暂不可用");

    public static Coverage coverage(DiagnosisResult r) {
        if (r == null || r.analystReports() == null || r.analystReports().isEmpty()) {
            return new Coverage(0, 0);
        }
        int valid = 0;
        for (var a : r.analystReports()) {
            if (usable(a.summary())) valid++;
        }
        return new Coverage(valid, r.analystReports().size());
    }

    private static boolean usable(String text) {
        if (text == null || text.isBlank()) return false;
        boolean marker = FAILURE_MARKERS.stream().anyMatch(text::contains);
        // 失败哨兵都很短；长报告里引用"暂不可用"不能整篇判废
        return !marker || text.length() >= 200;
    }

    /** 人读摘要（含耗时）。 */
    public static String of(DiagnosisResult r, long elapsedMs) {
        var sb = new StringBuilder();
        sb.append("名称：").append(r.tickerName() == null ? r.ticker() : r.tickerName()).append('\n');
        if (r.degraded()) {
            // 降级结果的 decision 只是 HOLD 占位，不能当建议展示
            sb.append("决策：已降级（数据不足，不构成决策建议）\n");
        } else {
            sb.append("决策：").append(r.decision() == null ? "UNKNOWN" : r.decision().name())
                .append('\n');
        }
        if (r.confidence() != null) {
            sb.append("置信度：").append(r.confidence().setScale(0, java.math.RoundingMode.HALF_UP))
                .append("%\n");
        }
        if (r.position() != null && r.position().signum() > 0) {
            sb.append("建议仓位：").append(r.position().setScale(0, java.math.RoundingMode.HALF_UP))
                .append("%\n");
        }
        var coverage = coverage(r);
        if (coverage.total() > 0) {
            sb.append("分析覆盖：").append(coverage.valid()).append('/').append(coverage.total())
                .append(" 位分析师有效\n");
        }
        if (r.degraded()) {
            sb.append("降级：").append(r.degradedReason() == null || r.degradedReason().isBlank()
                ? "数据不足" : r.degradedReason()).append('\n');
            sb.append("注意：本次没有可用结论，不要据此下单。\n");
        }
        if (r.reasoning() != null && !r.reasoning().isBlank()) {
            String reasoning = r.reasoning().strip();
            sb.append("理由：").append(reasoning.length() > 300
                ? reasoning.substring(0, 300) + "…" : reasoning).append('\n');
        }
        if (r.risk() != null && !r.risk().isBlank()) {
            sb.append("核心风险：").append(r.risk().strip()).append('\n');
        }
        if (r.exitPlan() != null && !r.exitPlan().isBlank()) {
            sb.append("退出计划：").append(r.exitPlan().strip()).append('\n');
        }
        sb.append("耗时：").append(elapsedMs).append("ms");
        return sb.toString();
    }
}
