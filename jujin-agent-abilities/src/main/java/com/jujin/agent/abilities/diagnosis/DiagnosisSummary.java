package com.jujin.agent.abilities.diagnosis;

import com.jujin.agent.assess.core.DiagnosisResult;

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

    /** 人读摘要（含耗时）。 */
    public static String of(DiagnosisResult r, long elapsedMs) {
        var sb = new StringBuilder();
        sb.append("名称：").append(r.tickerName() == null ? r.ticker() : r.tickerName()).append('\n');
        sb.append("决策：").append(r.decision() == null ? "UNKNOWN" : r.decision().name()).append('\n');
        if (r.confidence() != null) {
            sb.append("置信度：").append(r.confidence().setScale(0, java.math.RoundingMode.HALF_UP))
                .append("%\n");
        }
        if (r.position() != null && r.position().signum() > 0) {
            sb.append("建议仓位：").append(r.position().setScale(0, java.math.RoundingMode.HALF_UP))
                .append("%\n");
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
