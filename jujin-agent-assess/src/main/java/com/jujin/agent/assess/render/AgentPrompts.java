package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.MarketLabels;
import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.assess.core.PromptRules;
import com.jujin.agent.storage.Market;
import com.jujin.agent.runtime.prompt.PromptMarkdown;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;

import java.util.Map;

import java.util.List;

/**
 * **agent 模式的提示词** —— 入口交给 PM，由它自己决定找哪个节点问什么。
 *
 * <h2>与 DAG 提示词的区别</h2>
 * DAG 里 PM 收到的是整理好的 11 个 section（辩论摘要、计划、交易方案……），
 * 它只做决定。这里没有那些东西：PM 拿到一份**简报**、一张**可咨询的花名册**，
 * 自己去取证据。所以正文需要交代三件 DAG 版本不需要交代的事：
 * <ol>
 *   <li>工具怎么用（run_analyst 是"完整跑一遍该维度"，ask_analyst 是"追问一句"）；</li>
 *   <li>**可以跳过** —— 无关维度不查是允许的，但要在理由里说明为什么不查；</li>
 *   <li>**每条结论都要指得回某次咨询** —— 否则它会凭简报编数字。</li>
 * </ol>
 *
 * <p>正文与装配都在 render：{@code check-packages.sh} ⑨/⑪ 要求提示词只能从这里出。
 */
public final class AgentPrompts {

    private AgentPrompts() {}

    /** PM 的岗位说明（系统提示词）—— 纪律块在前，字段上限在后。 */
    public static String pmAgentSystem(Market market) {
        String label = MarketLabels.marketLabel(market);
        return SystemPrompts.system(PromptMarkdown.load(
            AgentPrompts.class, "prompts/agent-pm-system.md",
            Map.of("identity", RoleCatalog.STANDARD.identity("pm"), "label", label,
                "pmDecisionCore", PromptRules.PM_DECISION_CORE)),
            "llm_pm_reasoning=600", "llm_pm_risk=120",
            "llm_pm_exit_plan=160", "llm_pm_stockholders_plan=160");
    }

    /**
     * 第一轮用户消息：**简报 + 花名册**。
     *
     * <p>简报只给"不查也能知道的事实"（价格、估值、技术摘要），不给任何分析结论 ——
     * 结论必须来自它自己打开的节点，这是 agent 模式与 DAG 模式的根本区别。
     *
     * @param snapshot     价格/估值/技术摘要等事实行（已格式化）
     * @param analystLines 花名册，每行形如 {@code market — 技术面}
     */
    public static String briefing(String code, String name, Market market, String date,
                                  String style, String snapshot, List<String> analystLines) {
        String displayName = name == null || name.isBlank() ? code : name;
        String snapshotBlock = snapshot == null || snapshot.isBlank()
            ? "" : "已知事实（未经分析）：\n" + snapshot + "\n\n";
        String roles = analystLines == null ? "" : analystLines.stream()
            .map(line -> "- " + line)
            .collect(java.util.stream.Collectors.joining("\n"));
        String body = PromptMarkdown.load(AgentPrompts.class, "prompts/agent-briefing.md",
            Map.of("name", displayName, "code", code,
                "market", MarketLabels.marketLabel(market), "date", date,
                "style", style == null ? "" : style,
                "snapshotBlock", snapshotBlock, "analystLines", roles));
        return SystemPrompts.user(body);
    }

    /** 兜底请求：在 briefing 后追加"只输出最终 JSON"，由 section 统一拼接。 */
    public static String strictJson(String briefing) {
        return PromptSections.assemble("", java.util.List.of(
            new PromptSection("briefing", 0, briefing),
            new PromptSection("instruction", 10,
                "现在只输出最终结论：严格 JSON，不要任何解释文字。")));
    }
}
