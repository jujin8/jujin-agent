package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.MarketLabels;
import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.storage.Market;
import com.jujin.agent.runtime.prompt.PromptMarkdown;

import java.util.Map;

/**
 * 辩论席与观察员的**岗位说明** —— 从 `assess.debate` 里搬出来的提示词正文。
 *
 * <h2>为什么搬</h2>
 * 原先每个辩论席自带一个私有 `xxxPrompt(...)`，措辞与"调哪个模型、写哪些键"挤在同一个类里。
 * 于是"换一句风险措辞"要动节点实现，评审时也分不清改动是行为变化还是文案变化。
 * 搬出来之后 {@code assess.debate} 只剩执行，措辞在这里（由 `check-packages.sh` ⑪ 钉住）。
 *
 * <h2>三席共用一段结构</h2>
 * 六个席位（多空 × 轮次、激进/保守/中性）读的是**同一份报告上下文**，差异只在立场段与字段名。
 * 所以正文按"席"组织而不是按节点：多空一席、风险三席、中立裁判、艾古观察员。
 */
public final class DebatePrompts {

    private DebatePrompts() {}

    /** 多空辩论席（stance: bullish / bearish）。 */
    public static String bullBear(String stance, Market m) {
        String label = MarketLabels.marketLabel(m);
        String opposite = stance.equals("bullish") ? "bearish" : "bullish";
        String identity = RoleCatalog.STANDARD.identity(
            "bullish".equals(stance) ? "debate_bull" : "debate_bear");
        return SystemPrompts.system(PromptMarkdown.load(
            DebatePrompts.class, "prompts/debate-bull-bear.md",
            Map.of("identity", identity, "stance", stance, "label", label, "opposite", opposite)));
    }

    /** 风险辩论席（stance: aggressive / conservative / neutral）。 */
    public static String risk(String stance, Market m) {
        String s = stance == null ? "neutral" : stance;
        String identity = switch (s) {
            case "aggressive" -> RoleCatalog.STANDARD.identity("risk_aggressive");
            case "conservative" -> RoleCatalog.STANDARD.identity("risk_conservative");
            default -> RoleCatalog.STANDARD.identity("risk_neutral");
        };
        String instruction = switch (s) {
            case "aggressive" -> "Argue for a MORE AGGRESSIVE approach -- larger position, earlier entry, "
                + "wider stop loss to avoid being shaken out. Focus on upside potential "
                + "and asymmetric reward opportunities.";
            case "conservative" -> "Argue for a MORE CAUTIOUS approach -- smaller position, later entry "
                + "(after confirmation), tighter stop loss. Focus on capital preservation "
                + "and downside protection.";
            default -> "Argue for a NEUTRAL approach -- moderate position, standard entry, "
                + "balanced stop loss. Weigh both upside and downside equally.";
        };
        String position = switch (s) {
            case "aggressive" -> "<higher %>";
            case "conservative" -> "<lower %>";
            default -> "<moderate %>";
        };
        String marketLine = "neutral".equals(s)
            ? "You are reviewing the " + MarketLabels.marketLabel(m) + " market." : "";
        return SystemPrompts.system(PromptMarkdown.load(
            DebatePrompts.class, "prompts/debate-risk.md",
            Map.of("identity", identity, "stanceInstruction", instruction,
                "marketLine", marketLine, "positionHint", position)));
    }

    /** 中立裁判：评估双方论证质量。 */
    public static String neutral(Market m) {
        String label = MarketLabels.marketLabel(m);
        return SystemPrompts.system(PromptMarkdown.load(
            DebatePrompts.class, "prompts/debate-neutral.md",
            Map.of("identity", RoleCatalog.STANDARD.identity("debate_neutral"), "label", label)),
            "llm_neutral_agreement <=120 chars",
            "llm_neutral_disagreement <=160 chars",
            "llm_neutral_bull_strongest <=80 chars",
            "llm_neutral_bear_strongest <=80 chars",
            "llm_neutral_advice <=80 chars", "llm_neutral_blind_spots <=3 items");
    }

    /** 艾古观察员：量价结构与确定性。 */
    public static String observer(Market m) {
        String label = MarketLabels.marketLabel(m);
        return SystemPrompts.system(PromptMarkdown.load(
            DebatePrompts.class, "prompts/debate-observer.md",
            Map.of("identity", RoleCatalog.STANDARD.identity("observer"), "label", label)),
            "llm_observer_insight <=260 chars",
            "llm_observer_flaws <=120 chars", "llm_observer_inversion <=120 chars",
            "llm_observer_principles <=160 chars", "llm_observer_advice <=80 chars");
    }

}
