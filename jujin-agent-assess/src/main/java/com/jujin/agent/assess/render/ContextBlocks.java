package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.core.NodeOutput;
import com.jujin.freeway.flow.FlowContext;

/**
 * 把上游节点的产出**拼成下游提示词里的那一段** —— 用户消息的正文块。
 *
 * <h2>为什么在 render 而不在节点类里</h2>
 * 这四个方法原先分别是 {@code Observer} / {@code DebateNeutral} / {@code AssumptionExtractor} /
 * {@code CatalystHunter} 的静态方法，而 {@link PmPrompt} 又要调用它们拼 PM 的消息 ——
 * 于是 {@code render → debate}、{@code render → analyst} 两条反向依赖成立，
 * 与 {@code debate → render}、{@code analyst → render}（提示词装配）凑成包级环。
 *
 * <p>环的根因不是"谁调得多"，而是**职责放错了位置**：这些方法一行 LLM 都不碰、
 * 一行数据都不取，只做"把 ctx 里的字段排成一段中文"。那是渲染，不是节点执行。
 * 搬到 render 之后方向变成单向：节点生产事实，render 决定怎么说。
 *
 * <p>口径统一：都从 {@link NodeOutput#output} 判断"上游到底跑没跑"，
 * 没跑就返回空串 —— **空串意味着这一段不出现**，而不是"这里出现了「无」"。
 */
public final class ContextBlocks {

    private ContextBlocks() {}

    /**
     * 七份原始分析师报告（前置数据质量评估）—— 下游几乎每个 LLM 节点的共同输入块。
     *
     * <p>原先住在 {@code DebateBullBear} 里，于是 4 个辩论席、2 个提取器都要 import 辩论类
     * 才能拿到它（{@code analyst → debate} 的反向依赖）。它一行 LLM 都不碰，
     * 只是把 ctx 里的报告排成一段 —— 属于渲染。
     */
    public static String analystReports(FlowContext ctx) {
        var sb = new StringBuilder();
        String qGate = ctx.<String>getOrDefault(KEY.QUALITY_SUMMARY, "");
        if (!qGate.isBlank()) {
            sb.append("=== 数据质量评估 (低质量报告需降权使用) ===\n")
                .append(qGate)
                .append("\n\n");
        }
        sb.append("=== 7份原始分析师报告 ===\n");
        for (var a : RoleCatalog.STANDARD.analysts()) {
            sb.append("### ").append(a.label()).append("分析师 ###\n");
            String report = NodeOutput.output(ctx, a.id());
            sb.append(report != null ? report : "无").append("\n\n");
        }
        return sb.toString();
    }

    /** 艾古观察员的独立审视。 */
    public static String observer(FlowContext ctx) {
        String summary = NodeOutput.output(ctx, "observer");
        if (summary == null || summary.isBlank()) return "";
        var sb = new StringBuilder();
        sb.append("=== 艾古理论观察员 独立审视 ===\n");
        String insight = ctx.<String>getAs(KEY.OBSERVER_INSIGHT);
        if (insight != null && !insight.isBlank()) sb.append("核心发现: ").append(insight).append("\n");
        String flaws = ctx.<String>getAs(KEY.OBSERVER_FLAWS);
        if (flaws != null && !flaws.isBlank()) sb.append("量价盲区: ").append(flaws).append("\n");
        String inversion = ctx.<String>getAs(KEY.OBSERVER_INVERSION);
        if (inversion != null && !inversion.isBlank()) sb.append("反趋势推演: ").append(inversion).append("\n");
        String principles = ctx.<String>getAs(KEY.OBSERVER_PRINCIPLES);
        if (principles != null && !principles.isBlank()) sb.append("路线图阶段: ").append(principles).append("\n");
        String quality = ctx.<String>getAs(KEY.OBSERVER_QUALITY);
        if (quality != null) sb.append("确定性等级: ").append(quality).append("\n");
        String advice = ctx.<String>getAs(KEY.OBSERVER_ADVICE);
        if (advice != null && !advice.isBlank()) sb.append("给 PM 的艾古忠告: ").append(advice).append("\n");
        return sb.toString();
    }

    /** 中立方裁判的评估。 */
    public static String neutral(FlowContext ctx) {
        String summary = NodeOutput.output(ctx, "neutral_debate");
        if (summary == null || summary.isBlank()) return "";

        var sb = new StringBuilder();
        sb.append("=== 中立方辩论裁判评估 ===\n");

        String netTilt = ctx.<String>getAs(KEY.NEUTRAL_NET_TILT);
        if (netTilt != null) sb.append("净倾向: ").append(netTilt).append("\n");

        String stronger = ctx.<String>getAs(KEY.NEUTRAL_STRONGER_SIDE);
        if (stronger != null) sb.append("论据更强方: ").append(stronger).append("\n");

        String agreement = ctx.<String>getAs(KEY.NEUTRAL_AGREEMENT);
        if (agreement != null && !agreement.isBlank()) sb.append("双方共识: ").append(agreement).append("\n");

        String disagreement = ctx.<String>getAs(KEY.NEUTRAL_DISAGREEMENT);
        if (disagreement != null && !disagreement.isBlank()) sb.append("核心分歧: ").append(disagreement).append("\n");

        String bullBest = ctx.<String>getAs(KEY.NEUTRAL_BULL_STRONGEST);
        if (bullBest != null && !bullBest.isBlank()) sb.append("牛方最强论据: ").append(bullBest).append("\n");

        String bearBest = ctx.<String>getAs(KEY.NEUTRAL_BEAR_STRONGEST);
        if (bearBest != null && !bearBest.isBlank()) sb.append("空方最强论据: ").append(bearBest).append("\n");

        String blind = ctx.<String>getAs(KEY.NEUTRAL_BLIND_SPOTS);
        if (blind != null && !blind.isBlank()) sb.append("盲点: ").append(blind).append("\n");

        String advice = ctx.<String>getAs(KEY.NEUTRAL_ADVICE);
        if (advice != null && !advice.isBlank()) sb.append("给PM的建议: ").append(advice).append("\n");

        String conf = ctx.<String>getAs(KEY.NEUTRAL_CONFIDENCE);
        if (conf != null) sb.append("评估置信度: ").append(conf).append("\n");

        return sb.toString();
    }

    /** 关键假设评估（可注入 Manager / PM 两处）。 */
    public static String assumptions(FlowContext ctx) {
        String summary = NodeOutput.output(ctx, "assumptions");
        String assumptions = ctx.<String>getAs(KEY.ASSUMPTIONS);
        String risks = ctx.<String>getAs(KEY.ASSUMPTION_RISKS);

        if ((summary == null || summary.isBlank())
            && (assumptions == null || assumptions.isBlank())
            && (risks == null || risks.isBlank())) return "";

        var sb = new StringBuilder();
        sb.append("=== 关键假设评估 ===\n");
        if (summary != null && !summary.isBlank()) sb.append(summary).append("\n\n");
        if (assumptions != null && !assumptions.isBlank())
            sb.append("关键假设:\n").append(assumptions).append("\n");
        if (risks != null && !risks.isBlank())
            sb.append("假设风险:\n").append(risks).append("\n");
        return sb.toString();
    }

    /** 催化事件。 */
    public static String catalyst(FlowContext ctx) {
        String s = NodeOutput.output(ctx, "stage_catalyst");
        if (s == null || s.isBlank()) return "";
        var sb = new StringBuilder("=== 催化事件分析 ===\n");
        sb.append(s).append("\n");
        String events = ctx.<String>getAs(KEY.CATALYST_EVENTS);
        if (events != null && !events.isBlank()) sb.append(events).append("\n");
        String watch = ctx.<String>getAs(KEY.CATALYST_NEAR_TERM_WATCH);
        if (watch != null && !watch.isBlank()) sb.append("近期关注: ").append(watch).append("\n");
        return sb.toString();
    }
}
