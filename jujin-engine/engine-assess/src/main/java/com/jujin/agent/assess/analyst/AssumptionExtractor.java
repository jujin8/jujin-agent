package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.render.AnalystPrompts;
import com.jujin.agent.assess.render.ContextBlocks;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.assess.contract.AssumptionsInput;
import com.jujin.agent.assess.contract.AssumptionsOutput;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;

/**
 * Extracts and evaluates all implicit assumptions from analyst reports.
 *
 * <p>Runs after the 7 analysts but before the Manager synthesizes. For each
 * assumption, it rates reliability (high/medium/low) and identifies which
 * assumptions are most critical — if they're wrong, the whole thesis collapses.
 *
 */
public final class AssumptionExtractor {

    private static final Logger LOG = LoggerFactory.getLogger(AssumptionExtractor.class);
    private final LlmClient fastLlm;

    @Inject
    public AssumptionExtractor(LlmClient fastLlm) {
        this.fastLlm = fastLlm;
    }

    public void extract(FlowContext ctx) {
        var input = new AssumptionsInput(ctx);
        LOG.info("Assumption extraction starting for {}", input.code());

        var sections = new ArrayList<PromptSection>();
        PromptSections.add(sections, "reports", ContextBlocks.analystReports(ctx));
        PromptSections.add(sections, "thesis",
            "=== 投资论点 ===\n" + (input.thesis() != null ? input.thesis() : "(未生成)"));
        String fullInput = PromptSections.assemble("", sections);
        JsonObject r = null;
        try {
            r = fastLlm.chatStructured(AnalystPrompts.assumptions(), fullInput);
        } catch (Exception e) {
            LOG.warn("Assumption extraction first attempt failed: {} — retrying with short prompt", e.getMessage());
            try {
                r = fastLlm.chatStructured(AnalystPrompts.assumptionsShort(), fullInput);
            } catch (Exception e2) {
                LOG.error("Assumption extraction retry also failed: {}", e2.getMessage(), e2);
            }
        }
        // 空对象 = parseJsonSafely 失败的返回形态 — 与调用异常同路，不洗白
        if (r != null && !r.isEmpty()) {
            AssumptionsOutput.commit(ctx, r);
        } else {
            AssumptionsOutput.commitError(ctx, r == null
                ? "both attempts failed"
                : "LLM 响应未解析出 JSON（两次尝试）");
        }
    }

    /** Shorter fallback prompt — less demanding, higher success rate. */

}
