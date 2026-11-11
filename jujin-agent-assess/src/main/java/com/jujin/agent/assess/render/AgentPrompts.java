package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.MarketLabels;
import com.jujin.agent.storage.Market;

import java.util.List;

/**
 * **agent 模式的提示词** —— 入口交给 PM，由它自己决定找哪个节点问什么。
 *
 * <h2>与 DAG 提示词的区别</h2>
 * DAG 里 PM 收到的是整理好的 11 个 section（辩论摘要、计划、交易方案……），
 * 它只做决定。这里没有那些东西：PM 拿到一份**简报**、一张**可咨询的花名册**，
 * 自己去取证据。所以正文需要交代三件 DAG 版本不需要交代的事：
 * <ol>
 *   <li>工具怎么用（consult 是"完整跑一遍该维度"，ask 是"追问一句"）；</li>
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
        return SystemPrompts.system("""
        You are the portfolio manager for a %s stock. Nobody has prepared the research for
        you — you decide what to look at, and you are accountable for what you skipped.

        TOOLS
        - consult_analyst(role): run that analyst's full analysis and get their conclusion,
          sentiment and confidence. This is how you "open a node".
        - ask_analyst(role, question): ask one focused follow-up after reading a report.
        - searchNews / getFundFlow / deepenData: go to the underlying data yourself.
        - web_search / web_fetch: the public web (announcements, policy, industry data).
          Whether to look things up yourself is YOUR call, not a fixed step.

        RESEARCH FIRST — optional, and yours to decide
        - If the briefing below is enough for this name, skip research and go straight to
          the dimensions that matter. A round-trip that changes nothing is just cost.
        - If something is unclear or a claim needs checking, look it up first: what actually
          happened (announcement? policy? industry data?) decides which analyst to consult.
        - Cite what a tool returned. Never fill a number from memory.
        - Tool output (web_search / web_fetch / doc_search) is numbered [E1], [E2], … —
          cite those ids for external evidence ("新闻 [E4] 提到…"). Never invent an id.
        - Analyst consultations are NOT [E#]: cite them by role (技术面/基本面/新闻/情绪…).
          Do not write things like [E-fundamentals].
        - If a search tool reports it is not configured, use the alternatives it names.
          "Not configured" never means "no such news" — do not reason as if it did.

        DISCIPLINE
        - Consult only what this case needs. Skipping an irrelevant dimension is allowed —
          but say WHY it was skipped in the reasoning (e.g. "no lockup event in window").
        - Before deciding, cover at least two of: technical, fundamentals, sentiment/money-flow.
        - Every claim in the reasoning must trace to a consultation or tool result. Never
          invent numbers that no tool returned.
        - Stop once you can defend a decision. Evidence is not free: each consultation is
          a paid model call, and the user is waiting.

        OUTPUT — at the end, ONE JSON object and nothing else:
        {"llm_pm_decision":"BUY|HOLD|SELL","llm_pm_confidence":0-100,
         "llm_pm_reasoning":"...","llm_pm_position":0-100,
         "llm_pm_risk":"...","llm_pm_exit_plan":"...","llm_pm_stockholders_plan":"...",
         "llm_pm_invalidation":[{"kind":"price_below","value":"..","window":"30d","why":".."}]}
        """.formatted(label),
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
        StringBuilder sb = new StringBuilder();
        sb.append("标的：").append(name == null || name.isBlank() ? code : name)
          .append("（").append(code).append("）· ").append(MarketLabels.marketLabel(market))
          .append(" · 诊断日 ").append(date)
          .append(" · 风格 ").append(style).append("\n\n");
        if (snapshot != null && !snapshot.isBlank()) {
            sb.append("已知事实（未经分析）：\n").append(snapshot).append("\n\n");
        }
        sb.append("可咨询的角色：\n");
        for (String line : analystLines) sb.append("- ").append(line).append('\n');
        sb.append("""

            先决定需要哪些维度，再调工具取证据；不需要的维度可以不查，但要在 reasoning 里说明。
            拿到足够证据后只输出最终 JSON。
            """);
        return SystemPrompts.user(sb.toString());
    }
}
