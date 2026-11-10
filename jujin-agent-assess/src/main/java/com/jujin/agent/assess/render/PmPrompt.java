package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.InvestStyle;
import com.jujin.agent.assess.contract.PmInput;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.freeway.flow.FlowContext;

/**
 * PM 终判的**提示词装配** —— 从 {@link PmInput} 搬出来的那一半。
 *
 * <h2>为什么装配要读的上下文块也在 render</h2>
 * 原先这里直接调 {@code analyst.AssumptionExtractor.buildContext} / {@code debate.Observer.buildContext}
 * 之类的静态方法 —— 于是 {@code render} 反向依赖实现包，与 {@code analyst/debate → render}
 * （提示词装配）凑成包级环（2026-11-11 收口时被 check-cycles 拦下）。
 * 那些方法只做"把 ctx 排成一段中文"，不碰 LLM 也不取数，属于渲染：现在归 {@link ContextBlocks}
 * 与 {@link DebateSummarizer}，方向变成单向 —— 节点生产事实，render 决定怎么说。
 *
 * <p>装配规则本身没变（分段计量、记忆去重、顺序），只是换了家。
 */
public final class PmPrompt {

    /** 装配结果：文本 + 各段字符数（回答"PM 输入被谁撑大的"）。 */
    public record Result(String text, java.util.Map<String, Integer> sections) { }

    /**
     * 构建传给 LLM 的完整决策上下文。
     * 整合行情、估值、财务、风险、论点、记忆、计划、交易方案、辩论摘要。
     */
    public static Result build(FlowContext ctx, PmInput in, DiagnosisMemories memories,
                              int debateRounds, int riskRounds,
                              boolean debateCompress,
                              InvestStyle investStyle) {
        var prompt = new PmPrompt();
        StringBuilder full = new StringBuilder();

        // 行情
        var ts = in.technicalSummary();
        if (ts != null) {
            full.append("=== 当前行情 ===\n最新收盘: ").append(ts.latestClose())
                .append(" | 5日涨跌: ").append(ts.chg5d()).append("%")
                .append(" | 60日最高: ").append(ts.high60d())
                .append(" | 60日最低: ").append(ts.low60d()).append("\n");
            String pe = in.quotePe();
            String ttm = in.quotePeTtm();
            String pb = in.quotePb();
            if (pe != null && !pe.isBlank())
                full.append("PE(静): ").append(pe)
                    .append(ttm != null && !ttm.isBlank() ? " | PE(TTM): " + ttm : "")
                    .append(pb != null && !pb.isBlank() ? " | PB: " + pb : "")
                    .append("\n");
            full.append("\n");
        }

        // 结构化财务
        String fin = in.structuredFinancials();
        if (fin != null && !fin.isBlank()) full.append(fin).append('\n');

        // 风险 + 论点
        prompt.appendSection(full, "风险量化指标", in.volatilityMetrics());
        prompt.appendSection(full, "投资论点", in.thesis());

        // 诊断记忆（历史准确率 + 过去判断反思）
        if (memories != null) {
            String sid = in.investStyleId();
            String c = in.code();
            // **去重**：getPastContextForPrompt 打的是「同标的、同风格、最新一条」，
            // 而 getPastContextFull 的第一段打的正是同一条（且更全：多出 reasoning）。
            // 两段都拼 = 同一个决策在 PM 输入里出现两次 —— 实测 PM 输入 6.2k tokens，
            // 这类重复对 thinking 模型的耗时是直接成本。
            String history = memories.of(ctx).getPastContextFull(c, sid);
            if (history.isBlank()) {
                // 完全没有历史时才回退到单条摘要（它带一句"结合上次经验"的行为提示）
                history = memories.of(ctx).getPastContextForPrompt(c, sid);
            } else {
                history = history + "\n请结合上述历史判断的经验教训做出本次决策。\n";
            }
            prompt.note("记忆-历史判断", history);
            prompt.appendText(full, history);
            var cal = memories.of(ctx).getCalibrationContext(c, sid);
            prompt.note("记忆-校准", cal);
            prompt.appendText(full, cal);
        }

        // 观察员
        var obs = ContextBlocks.observer(ctx);
        prompt.note("观察员", obs);
        prompt.appendText(full, obs);

        // 计划 + 交易
        prompt.appendSection(full, "投资计划", in.investmentPlan());
        String horizon = in.planHorizon();
        if (!horizon.isBlank())
            full.append("[计划持仓周期: ").append(horizon)
                .append(" | 风格要求: ").append(investStyle.time().defaultHorizon()).append("]\n");
        String rr = in.planRiskReward();
        if (!rr.isBlank()) full.append("[风险收益比: ").append(rr).append("]\n");
        prompt.appendSection(full, "交易方案", in.traderPlan());

        // 辩论摘要
        var riskSum = DebateSummarizer.summarizeRisk(ctx, riskRounds, debateCompress);
        prompt.note("辩论摘要-风险", riskSum);
        prompt.appendText(full, riskSum);
        var debateSum = DebateSummarizer.summarizeDebate(ctx, debateRounds, debateCompress);
        prompt.note("辩论摘要-多空", debateSum);
        prompt.appendText(full, debateSum);

        // 假设 + 中立 + 催化
        var asm = ContextBlocks.assumptions(ctx);
        prompt.note("关键假设", asm);
        prompt.appendText(full, asm);
        var neu = ContextBlocks.neutral(ctx);
        prompt.note("中立裁判", neu);
        prompt.appendText(full, neu);
        var cat = ContextBlocks.catalyst(ctx);
        prompt.note("催化剂", cat);
        prompt.appendText(full, cat);

        return new Result(full.toString(),
            java.util.Collections.unmodifiableMap(prompt.sections));
    }

    /**
     * 各段字符数（便于回答"PM 输入到底被谁撑大的"）。
     *
     * <p>没有这个计量，"瘦身 PM"只能靠猜 —— 而实测显示 PM 输入会随记忆累积单调增长，
     * 猜错方向就会去删一个本来只有几百字的段落。
     */
    private final java.util.LinkedHashMap<String, Integer> sections = new java.util.LinkedHashMap<>();

    /** 各段字符数快照（构建后可用）。 */
    public java.util.Map<String, Integer> sectionSizes() {
        return java.util.Collections.unmodifiableMap(sections);
    }

    private void note(String label, String body) {
        if (body != null && !body.isBlank()) sections.merge(label, body.length(), Integer::sum);
    }

    private void appendSection(StringBuilder sb, String title, String body) {
        if (body == null || body.isBlank()) return;
        note(title, body);
        sb.append("=== ").append(title).append(" ===\n").append(body).append("\n\n");
    }

    private void appendText(StringBuilder sb, String text) {
        if (text != null && !text.isBlank()) {
            note("(raw)", text);
            sb.append(text).append("\n");
        }
    }
}

