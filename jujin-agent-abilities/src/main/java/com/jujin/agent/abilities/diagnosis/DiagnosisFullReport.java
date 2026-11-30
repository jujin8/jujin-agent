package com.jujin.agent.abilities.diagnosis;

import com.jujin.agent.assess.core.DiagnosisResult;

/**
 * 深挖的**完整正文** —— 只写进对象存储，供 {@code get_task_result} 分页读取。
 *
 * <p>与 {@link DiagnosisSummary} 的分工：
 * <ul>
 *   <li>summary 是工具/界面直接展示的结论摘要，必须短；</li>
 *   <li>full report 是审计与深读用的全文（各分析师原文、计划、辩论），
 *       不能默认塞回主上下文。</li>
 * </ul>
 *
 * <p>格式用 Markdown，不依赖 HTML 渲染；即使对象存储里的报告被下载，也能直接读。
 */
public final class DiagnosisFullReport {

    private DiagnosisFullReport() {}

    public static String of(DiagnosisResult r, long elapsedMs) {
        if (r == null) return "";
        var sb = new StringBuilder(4096);
        sb.append("# ").append(text(r.tickerName(), r.ticker())).append("（")
          .append(text(r.ticker(), "未知代码")).append("）诊股报告\n\n");
        sb.append("- 日期：").append(text(r.date(), "未知")).append('\n');
        sb.append("- 决策：").append(r.degraded() ? "已降级（数据不足，不构成决策建议）"
            : r.decision() == null ? "UNKNOWN" : r.decision().name()).append('\n');
        if (r.confidence() != null) {
            sb.append("- 置信度：").append(r.confidence().stripTrailingZeros().toPlainString())
              .append("%\n");
        }
        if (r.position() != null) {
            sb.append("- 建议仓位：").append(r.position().stripTrailingZeros().toPlainString())
              .append("%\n");
        }
        sb.append("- 耗时：").append(elapsedMs).append("ms\n\n");

        section(sb, "投资决策", r.reasoning());
        section(sb, "投资计划", r.investmentPlan());
        section(sb, "交易方案", r.tradingPlan());
        section(sb, "核心风险", r.risk());
        section(sb, "退出计划", r.exitPlan());
        section(sb, "建仓方案", r.stockholdersPlan());
        section(sb, "风险辩论", r.riskDebateSummary());
        section(sb, "多轮辩论", r.debateSummary());

        if (r.analystReports() != null && !r.analystReports().isEmpty()) {
            sb.append("## 分析师报告\n\n");
            for (var a : r.analystReports()) {
                if (a == null) continue;
                sb.append("### ").append(text(a.role(), "未知角色"));
                if (a.confidence() > 0) sb.append("（置信 ").append(a.confidence()).append("%）");
                sb.append("\n\n");
                if (a.sentiment() != null && !a.sentiment().isBlank()) {
                    sb.append("情绪：").append(a.sentiment()).append("\n\n");
                }
                sb.append(text(a.summary(), "（无正文）")).append("\n\n");
            }
        }
        if (r.degraded()) {
            sb.append("## 降级说明\n\n")
              .append(text(r.degradedReason(), "数据不足")).append("\n\n")
              .append("> 本次没有可用结论，不要据此下单。\n");
        }
        sb.append("---\n本报告为 AI 分析产物，不构成投资建议。\n");
        return sb.toString();
    }

    private static void section(StringBuilder sb, String title, String body) {
        if (body == null || body.isBlank()) return;
        sb.append("## ").append(title).append("\n\n")
          .append(body.strip()).append("\n\n");
    }

    private static String text(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }
}
