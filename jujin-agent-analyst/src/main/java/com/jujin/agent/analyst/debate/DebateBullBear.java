package com.jujin.agent.analyst.debate;

import com.jujin.agent.analyst.core.MarketLabels;

import com.jujin.agent.analyst.core.NodeOutput;

import com.jujin.agent.analyst.core.KEY;

import com.jujin.agent.analyst.core.AnalystRegistry;

import com.jujin.agent.analyst.store.DiagnosisMemory;

import com.jujin.agent.analyst.llm.LlmClient;

import com.jujin.agent.analyst.core.PromptRules;
import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class DebateBullBear {

    private static final Logger LOG = LoggerFactory.getLogger(
        DebateBullBear.class
    );
    private static final List<AnalystRegistry.Entry> ANALYSTS =
        AnalystRegistry.ALL;

    private final LlmClient fastLlm;
    private final DiagnosisMemory memory;

    @Inject
    public DebateBullBear(LlmClient fastLlm, DiagnosisMemory memory) {
        this.fastLlm = fastLlm;
        this.memory = memory;
    }

    public boolean runDebateRound(String side, int round, FlowContext ctx) {
        // 无共识提前终止：debate_sentiment 按 side 恒定（bull 恒 bullish），
        // "双方 sentiment 相同"只可能在双方都失败（neutral）时成立 — 那恰是
        // 最不该跳轮的时刻。旧的 consensusReached 因此删除（幻影机制）。
        if (side.equals("bull")) bullRound(round, ctx);
        else bearRound(round, ctx);
        return true;
    }

    private void bullRound(int round, FlowContext ctx) {
        doRound("bull", round, ctx, true);
    }

    private void bearRound(int round, FlowContext ctx) {
        doRound("bear", round, ctx, false);
    }

    private void doRound(
        String side,
        int round,
        FlowContext ctx,
        boolean isFirstSpeaker
    ) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);
        String nodeKey = side + "_" + round;

        String stance = side.equals("bull") ? "bullish" : "bearish";

        LOG.info("Debate {} R{} starting for {}", side, round + 1, code);

        String memCtx = "";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, side);
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }

        String conflicts = ctx.<String>getAs(KEY.THESIS_CONFLICTS);
        var ctx2 = new StringBuilder(
            com.jujin.agent.analyst.analyst.AnalystBase.stylePreface(ctx) + memCtx);
        if (conflicts != null && !conflicts.isBlank() && !"[]".equals(conflicts.strip())) {
            ctx2.append("=== 识别的矛盾 (辩论重点) ===\n")
                .append("以下矛盾由研究总监在分析报告中识别。你的辩论必须针对这些矛盾展开。\n")
                .append(conflicts).append("\n\n");
        }
        ctx2.append(buildAnalystReportContext(ctx))
            .append("\n=== 投资论点 ===\n")
            .append(ctx.<String>getAs(KEY.THESIS))
            .append("\n\n--- 辩论历史 ---\n");

        // **只带上一轮**，不再回灌全部历史。
        //
        // 原先 `for (pr = 0; pr < round; pr++)` 把每一轮的多空原文全塞进去：
        // 每段 ≤600 字，R3 的输入里就含 R1+R2 共 ~2,400 字的旧文本。
        // 而辩论的任务是"**逐点回应对方上一轮**论点" —— 回应只需要上一轮；
        // 更早的轮次已经被双方吸收进各自立场，重复回灌只是让输入线性膨胀。
        int last = round - 1;
        if (last >= 0) {
            String pb = ctx.<String>getAs(KEY.debate_argument("bull", last));
            String pe = ctx.<String>getAs(KEY.debate_argument("bear", last));
            if (pb != null) ctx2.append("\n第").append(last + 1).append("轮多方: ").append(pb).append("\n");
            if (pe != null) ctx2.append("第").append(last + 1).append("轮空方: ").append(pe).append("\n");
        }
        if (round > 0) ctx2.append("\n⚠️ 第")
            .append(round + 1)
            .append(
                "轮：深入挖掘新视角，不要重复之前观点。逐点回应对方上一轮论点。\n"
            );

        if (!isFirstSpeaker) {
            String thisBull = ctx.<String>getAs(KEY.debate_argument("bull", round));
            ctx2.append("\n本轮多方观点: ")
                .append(thisBull != null ? thisBull : "暂无")
                .append("\n");
        }

        JsonObject r = null;
        try {
            r = fastLlm.chatStructured(
                debatePrompt(market, stance),
                ctx2.toString()
            );
        } catch (Exception e) {
            LOG.error(
                "{} debate R{} failed: {}",
                side,
                round + 1,
                e.getMessage(),
                e
            );
        }

        if (r != null) {
            String fallback = "（" + side + "方第" + (round + 1) + "轮辩论内容生成异常）";
            String arg = NodeOutput.nv(r, KEY.LLM_DEBATE_ARGUMENT, fallback);
            if (fallback.equals(arg)) {
                LOG.warn("{} debate R{} argument field missing in LLM response", side, round + 1);
                // 契约破损锚点 — 与 risk/debate 失败路径同规范，gate/排障可见。
                ctx.put(KEY.error(nodeKey), side + " R" + (round + 1) + " 响应缺少 " + KEY.LLM_DEBATE_ARGUMENT);
            }
            ctx.put(KEY.debate_argument(side, round), arg);
            // 收敛度测量：只在 bear 轮收尾时记（此时本轮 bull 也已在 ctx 里）
            if ("bear".equals(side)) {
                com.jujin.agent.analyst.core.DebateConvergence.record(
                    ctx.getAs(KEY.CODE), round,
                    ctx.<String>getAs(KEY.debate_argument("bull", round)), arg,
                    round > 0 ? ctx.<String>getAs(KEY.debate_argument("bull", round - 1)) : null,
                    round > 0 ? ctx.<String>getAs(KEY.debate_argument("bear", round - 1)) : null);
            }
            ctx.put(KEY.debate_sentiment(side, round), stance);
            ctx.put(KEY.debate_summary(side, round), arg);
            ctx.put(KEY.debate_conviction(side, round),
                NodeOutput.nv(r, KEY.LLM_DEBATE_CONVICTION, "medium"));
            ctx.put(KEY.debate_confidence(side, round),
                NodeOutput.nv(r, KEY.LLM_DEBATE_CONFIDENCE, "medium"));
            NodeOutput.put(ctx, nodeKey, arg, stance);
            LOG.info(
                "{} debate R{} done for {} ({} ms)",
                side,
                round + 1,
                code,
                System.currentTimeMillis() - t0
            );
        } else {
            // 失败写全声明键集（否则 produces 校验每次刷 3 条假缺失）+ error 锚点。
            String failText = side + "辩论失败";
            ctx.put(KEY.debate_argument(side, round), failText);
            ctx.put(KEY.debate_sentiment(side, round), "neutral");
            ctx.put(KEY.debate_conviction(side, round), "low");
            ctx.put(KEY.debate_confidence(side, round), "low");
            ctx.put(KEY.debate_summary(side, round), failText);
            NodeOutput.put(ctx, nodeKey, failText, "neutral");
            ctx.put(KEY.error(nodeKey), "Debate round failed");
        }
    }

    public static String buildAnalystReportContext(FlowContext ctx) {
        var sb = new StringBuilder();
        String qGate = ctx.<String>getOrDefault(KEY.QUALITY_SUMMARY, "");
        if (!qGate.isBlank()) sb.append(
            "=== 数据质量评估 (低质量报告需降权使用) ===\n"
        )
            .append(qGate)
            .append("\n\n");
        sb.append("=== 7份原始分析师报告 ===\n");
        for (var a : ANALYSTS) {
            sb.append("### ").append(a.label()).append("分析师 ###\n");
            String report = NodeOutput.output(ctx, a.role());
            sb.append(report != null ? report : "无").append("\n\n");
        }
        return sb.toString();
    }

    private static String debatePrompt(Market m, String stance) {
        // 契约只留被消费的三个字段；role/keyEvidence/extremeScenario/
        // extremeProbability 从未被读取（role 是 stance 的回声），已删——省输出 token、契约不再撒谎。
        String label = MarketLabels.marketLabel(m);
        String opposite = stance.equals("bullish") ? "bearish" : "bullish";
        return (
            "You are a " +
            stance +
            " researcher for " +
            label +
            ". Review the investment thesis and debate history below.\n\n" +
            "Your job (ALL of it goes into the ONE argument field):\n" +
            "1. ARGUE from the " +
            stance +
            " perspective with specific evidence — strongest point first\n" +
            "Argue inside the philosophy frame given at the top: evidence that moves\n" +
            "ITS trigger variables weighs most.\n" +
            "2. STRESS-TEST the " +
            opposite +
            " case inside the same argument: name the extreme scenario that would\n" +
            "   destroy it and estimate its probability (1-100%)\n\n" +
            "Output as JSON: {\"llm_debate_argument\":\"<argument in Chinese, <=600 chars>\"," +
            "\"llm_debate_conviction\":\"high|medium|low\"," +
            "\"llm_debate_confidence\":\"high|medium|low\"}"
            + PromptRules.JSON_OUT
        );
    }
}
