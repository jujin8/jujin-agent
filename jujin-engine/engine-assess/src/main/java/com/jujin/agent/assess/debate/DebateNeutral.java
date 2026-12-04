package com.jujin.agent.assess.debate;

import com.jujin.agent.assess.render.ContextBlocks;
import com.jujin.agent.assess.render.DebatePrompts;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.assess.core.NodeOutput;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;

/**
 * Neutral debate referee — runs once after all bull_bear rounds complete.
 * Reviews the full debate transcript and produces a structured assessment of
 * argument quality, areas of agreement, blind spots, and a recommended net tilt.
 *
 * <p>Uses {@code deepLlm} because synthesis requires deeper reasoning than
 * fast adversarial generation.
 */
public final class DebateNeutral {

    private static final Logger LOG = LoggerFactory.getLogger(
        DebateNeutral.class
    );

    private final LlmClient deepLlm;
    private final DiagnosisMemories memories;

    @Inject
    public DebateNeutral(@Inject("deep") LlmClient deepLlm, DiagnosisMemories memories) {
        this.deepLlm = deepLlm;
        this.memories = memories;
    }

    /**
     * Evaluate the full bull_bear debate and produce a neutral assessment.
     *
     * @param ctx          flow context with all debate rounds already stored
     * @param debateRounds how many bull/bear rounds were run
     */
    public void evaluate(FlowContext ctx, int debateRounds) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);

        LOG.info("Neutral debate referee starting for {}", code);

        // Per-role memories for the neutral stance
        String memCtx = "";
        if (memories != null) {
            String hist = memories.of(ctx).getAnalystContextForPrompt(code, "neutral");
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }

        // Build context: analyst reports + thesis + FULL debate (all rounds, uncompressed)
        var sections = new ArrayList<PromptSection>();
        PromptSections.add(sections, "style",
            ctx.<String>getOrDefault(KEY.INVEST_STYLE_CTX, ""));
        PromptSections.add(sections, "memory", memCtx);
        PromptSections.add(sections, "reports", ContextBlocks.analystReports(ctx));
        PromptSections.add(sections, "thesis", "=== 投资论点 ===\n"
            + ctx.<String>getAs(KEY.THESIS));
        var debate = new StringBuilder("=== 多空辩论全文 ===\n");

        for (int r = 0; r < debateRounds; r++) {
            String bullArg = ctx.<String>getAs(KEY.debate_argument("bull", r));
            String bearArg = ctx.<String>getAs(KEY.debate_argument("bear", r));
            String bullConv = ctx.<String>getAs(KEY.debate_conviction("bull", r));
            String bearConv = ctx.<String>getAs(KEY.debate_conviction("bear", r));
            debate
                .append("\n第")
                .append(r + 1)
                .append("轮:\n");
            debate
                .append("多方(conviction=")
                .append(bullConv != null ? bullConv : "?")
                .append("): ")
                .append(bullArg != null ? bullArg : "(无)")
                .append("\n");
            debate
                .append("空方(conviction=")
                .append(bearConv != null ? bearConv : "?")
                .append("): ")
                .append(bearArg != null ? bearArg : "(无)")
                .append("\n");
        }

        PromptSections.add(sections, "debate", debate.toString());
        JsonObject r = null;
        try {
            r = deepLlm.chatStructured(DebatePrompts.neutral(market),
                PromptSections.assemble("", sections));
        } catch (Exception e) {
            LOG.error(
                "Neutral debate failed for {}: {}",
                code,
                e.getMessage(),
                e
            );
        }

        if (r != null) {
            ctx.put(KEY.NEUTRAL_NET_TILT, NodeOutput.nv(r, KEY.LLM_NEUTRAL_NET_TILT, "neutral"));
            ctx.put(KEY.NEUTRAL_STRONGER_SIDE, NodeOutput.nv(r, KEY.LLM_NEUTRAL_STRONGER_SIDE, "tie"));
            ctx.put(KEY.NEUTRAL_AGREEMENT, NodeOutput.nv(r, KEY.LLM_NEUTRAL_AGREEMENT, ""));
            ctx.put(KEY.NEUTRAL_DISAGREEMENT, NodeOutput.nv(r, KEY.LLM_NEUTRAL_DISAGREEMENT, ""));
            ctx.put(KEY.NEUTRAL_BULL_STRONGEST, NodeOutput.nv(r, KEY.LLM_NEUTRAL_BULL_STRONGEST, ""));
            ctx.put(KEY.NEUTRAL_BEAR_STRONGEST, NodeOutput.nv(r, KEY.LLM_NEUTRAL_BEAR_STRONGEST, ""));
            ctx.put(KEY.NEUTRAL_BLIND_SPOTS, NodeOutput.nv(r, KEY.LLM_NEUTRAL_BLIND_SPOTS, ""));
            ctx.put(KEY.NEUTRAL_ADVICE, NodeOutput.nv(r, KEY.LLM_NEUTRAL_ADVICE, ""));
            ctx.put(KEY.NEUTRAL_CONFIDENCE, NodeOutput.nv(r, KEY.LLM_NEUTRAL_CONFIDENCE, "medium"));

            // Build compact summary for SSE and PM
            String netTilt = NodeOutput.nv(r, KEY.LLM_NEUTRAL_NET_TILT, "neutral");
            String advice = NodeOutput.nv(r, KEY.LLM_NEUTRAL_ADVICE, "");
            String summary =
                "[中立方评估] 净倾向: " + netTilt + " | 建议: " + advice;
            NodeOutput.put(ctx, "neutral_debate", summary, netTilt);

            LOG.info(
                "Neutral debate done for {}: netTilt={} strongerSide={} ({} ms)",
                code,
                netTilt,
                NodeOutput.nv(r, KEY.LLM_NEUTRAL_STRONGER_SIDE, "tie"),
                System.currentTimeMillis() - t0
            );
        } else {
            ctx.put(KEY.NEUTRAL_NET_TILT, "neutral");
            NodeOutput.put(
                ctx,
                "neutral_debate",
                "[中立方评估] 评估失败",
                "neutral"
            );
            ctx.put(KEY.ERROR_NEUTRAL_DEBATE, "Neutral debate failed");
        }
    }

    /**
     * Build the neutral-debate assessment text for injection into Plan / PM context.
     * Returns empty string if no neutral assessment was run.
     */

}
