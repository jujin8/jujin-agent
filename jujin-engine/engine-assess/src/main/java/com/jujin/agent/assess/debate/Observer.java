package com.jujin.agent.assess.debate;

import com.jujin.agent.assess.render.ContextBlocks;
import com.jujin.agent.assess.render.DebatePrompts;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;
import com.jujin.agent.assess.core.AiguFactorSnapshot;
import com.jujin.agent.assess.core.AiguQuantFactorSource;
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
 * 艾古理论观察员 — 用量价背离、反趋势、庄影识别的框架审视全部诊断结果。
 *
 * <p><b>口径边界（2026-10-20 语义审计）</b>：本节点是<b>个股解读的叙事框架</b>，
 * 不是回测策略 aigu 的入场规则——aigu 的实际门控是"强势股回调续涨"
 * （见 {@code AiguPattern} 类 javadoc 的"语义边界"），其观察员忠告若按
 * "长期横盘 → 阴出 → 阳现"的读法给出，与策略真正的买入口径并不一致，
 * 参考时须按策略口径解读。
 *
 * <p>艾古理论的核心命题:
 * <ol>
 *   <li><b>反者道之动</b> — 趋势一旦形成确认，往往即将转势。</li>
 *   <li><b>量价背离</b> — 价涨量缩 = 衰竭，价跌量增 = 吸筹。</li>
 *   <li><b>庄的法则</b> — "有庄不见头，无庄不见底"。</li>
 *   <li><b>确定性追求</b> — 没有确定性的交易就是赌博。</li>
 *   <li><b>路线图</b> — 一切大牛股都有必经的轨迹。</li>
 * </ol>
 */
public final class Observer {

    private static final Logger LOG = LoggerFactory.getLogger(Observer.class);

    private final LlmClient deepLlm;
    private final DiagnosisMemories memories;
    private final AiguQuantFactorSource quantSource;

    @Inject
    public Observer(@Inject("deep") LlmClient deepLlm, DiagnosisMemories memories,
                    AiguQuantFactorSource quantSource) {
        this.deepLlm = deepLlm;
        this.memories = memories;
        this.quantSource = quantSource != null ? quantSource : AiguQuantFactorSource.NONE;
    }

    public void observe(FlowContext ctx, int debateRounds) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);

        LOG.info("Aigu-style observer watching for {}", code);

        String memCtx = "";
        if (memories != null) {
            String hist = memories.of(ctx).getAnalystContextForPrompt(code, "observer");
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }

        var sections = new ArrayList<PromptSection>();
        PromptSections.add(sections, "memory", memCtx);
        PromptSections.add(sections, "reports", ContextBlocks.analystReports(ctx));
        PromptSections.add(sections, "thesis", "=== 投资论点 (Research Manager) ===\n"
            + ctx.<String>getAs(KEY.THESIS));
        String neutralCtx = ContextBlocks.neutral(ctx);
        PromptSections.addHeading(sections, "中性裁判评估 (Neutral Debate Referee)",
            neutralCtx.isBlank() ? "(无)" : neutralCtx);

        var debate = new StringBuilder("=== 多空辩论全文 ===\n");
        for (int r = 0; r < debateRounds; r++) {
            String bull = ctx.<String>getAs(KEY.debate_argument("bull", r));
            String bear = ctx.<String>getAs(KEY.debate_argument("bear", r));
            if (bull != null || bear != null) {
                debate.append("\n第").append(r + 1).append("轮:\n");
                if (bull != null) debate.append("多方: ").append(bull).append("\n");
                if (bear != null) debate.append("空方: ").append(bear).append("\n");
            }
        }
        PromptSections.add(sections, "debate", debate.toString());

        String planText = ctx.<String>getAs(KEY.INVESTMENT_PLAN);
        if (planText != null && !planText.isBlank()) {
            PromptSections.add(sections, "plan", "=== 投资计划 ===\n" + planText);
        }
        String tradeText = ctx.<String>getAs(KEY.TRADER_PLAN);
        if (tradeText != null && !tradeText.isBlank()) {
            PromptSections.add(sections, "trader", "=== 交易方案 ===\n" + tradeText);
        }

        // 注入量化因子数据 — collect 节点已确定性写入（AiguFactorSnapshot），图外调用兜底现算
        String factorData = ctx.getAs(KEY.AIGU_FACTOR_DATA);
        if (factorData == null || factorData.isBlank()) {
            factorData = AiguFactorSnapshot.computeFrom(ctx);
        }
        PromptSections.addHeading(sections, "艾古量化因子(数值)", factorData);

        // 策略级理论因子（回测域 FactorEngine，经 SPI 桥接）— 与上方快照互补：
        // 快照=通用技术读数，此处=经过回测验证的艾古语义因子。不可用时静默降级。
        try {
            String quant = quantSource.compute(code, market);
            if (quant != null && !quant.isBlank()) {
                PromptSections.addHeading(sections, "艾古策略级因子(回测验证)",
                    "注意分值极性：标注[负向]的因子分值越高越是卖出信号。\n" + quant);
            }
        } catch (Exception e) {
            LOG.debug("Quant factor source failed for {}: {}", code, e.getMessage());
        }

        JsonObject r = null;
        try { r = deepLlm.chatStructured(DebatePrompts.observer(market),
            PromptSections.assemble("", sections)); }
        catch (Exception e) { LOG.error("Observer failed for {}: {}", code, e.getMessage(), e); }

        if (r != null) {
            String insight = NodeOutput.nv(r, KEY.LLM_OBSERVER_INSIGHT, "");
            String quality = NodeOutput.nv(r, KEY.LLM_OBSERVER_QUALITY, "adequate");
            ctx.put(KEY.OBSERVER_INSIGHT, insight);
            ctx.put(KEY.OBSERVER_INVERSION, NodeOutput.nv(r, KEY.LLM_OBSERVER_INVERSION, ""));
            ctx.put(KEY.OBSERVER_FLAWS, NodeOutput.nv(r, KEY.LLM_OBSERVER_FLAWS, ""));
            ctx.put(KEY.OBSERVER_PRINCIPLES, NodeOutput.nv(r, KEY.LLM_OBSERVER_PRINCIPLES, ""));
            ctx.put(KEY.OBSERVER_QUALITY, quality);
            ctx.put(KEY.OBSERVER_ADVICE, NodeOutput.nv(r, KEY.LLM_OBSERVER_ADVICE, ""));
            NodeOutput.put(ctx, "observer", "[艾古观察] " + insight, "neutral");
            LOG.info("Observer done for {}: thinkingQuality={} ({} ms)", code, quality, System.currentTimeMillis() - t0);
        } else {
            NodeOutput.put(ctx, "observer", "[艾古观察] 分析失败", "neutral");
            ctx.put(KEY.OBSERVER_QUALITY, "unavailable");
        }
    }

}
