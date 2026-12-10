package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.AnalystRole;
import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.assess.core.MarketLabels;
import com.jujin.agent.assess.core.PromptRules;
import com.jujin.agent.storage.Market;
import com.jujin.agent.runtime.prompt.PromptMarkdown;

import java.util.Map;

/**
 * 七位分析师的**岗位说明** —— 提示词正文的唯一存放处。
 *
 * <h2>为什么从分析师类里搬出来</h2>
 * 原先每个分析师都带一个 `protected String prompt(Market)`，于是"改一句措辞"要动节点类：
 * 一个只产出字符串的常量，和一个会调 LLM、写 FlowContext 的节点挤在同一个文件里。
 * 两者的变更理由完全不同（措辞 vs 取数与计算），却被迫一起编译、一起评审。
 *
 * <p>搬出来之后：{@code assess.analyst} 只剩"这个角色取什么数据、怎么算"，
 * 措辞在这里；{@code AnalystSupport} 按 {@link #forRole} 取正文，
 * 再由 {@link SystemPrompts#system} 拼上输出纪律。构建期断言
 * （`check-packages.sh` ⑪）要求 `assess/analyst` 里不再出现提示词正文。
 *
 * <h2>三个角色维度是分开的</h2>
 * <ul>
 *   <li><b>市场</b>（{@link Market}）→ 称呼与标尺不同（A股/港股/美股），见每个方法里的 label/currency；</li>
 *   <li><b>流派</b>（`investStyle`）→ 只有基本面分析师按流派换框架（momentum / garp / value），
 *       因为流派本来就是"看什么最重"的声明，硬套一套框架等于把它抹平；</li>
 *   <li><b>角色</b>（{@link AnalystRole}）→ 决定整段正文。</li>
 * </ul>
 *
 * <p>正文一律英文：与现有 7 个节点、辩论席、PM 的历史提示词一致，改动会动到已调好的产出风格。
 */
public final class AnalystPrompts {

    private AnalystPrompts() {}

    private static String prompt(String file, Map<String, String> vars) {
        return PromptMarkdown.load(AnalystPrompts.class, "prompts/" + file, vars);
    }

    private static String prompt(String file) {
        return PromptMarkdown.load(AnalystPrompts.class, "prompts/" + file);
    }

    /**
     * 角色 → 岗位说明。
     *
     * @param role        分析师角色（{@link AnalystRole} 里的常量；未登记的角色直接抛）
     * @param m           市场（决定称呼、币种、A股/港股/美股的特别提示）
     * @param investStyle 投资流派（只有基本面分支用到；null 视为 value）
     */
    public static String forRole(String role, Market m, String investStyle) {
        return switch (role) {
            case AnalystRole.TECHNICAL -> market(m);
            case AnalystRole.FUNDAMENTALS -> fundamentals(m, investStyle);
            case AnalystRole.SENTIMENT -> sentiment(m);
            case AnalystRole.NEWS -> news(m);
            case AnalystRole.POLICY -> policy();
            case AnalystRole.LOCKUP -> lockup();
            case AnalystRole.HOT_MONEY -> hotMoney();
            default -> throw new IllegalStateException(
                "没有为角色 '" + role + "' 定义提示词 —— 新增分析师时请在 AnalystPrompts 里登记");
        };
    }

    /**
     * 分析师的**整段系统提示词**：岗位说明 + 输出纪律 + 字段上限。
     *
     * <p>装配规则（纪律块在前）由 {@link SystemPrompts#system} 统一，这里只补上"分析师
     * 统一要求 llm_summary ≤200 字符"这一条 —— 它是所有角色的共同上限，不该由每个角色重复写。
     */
    public static String systemFor(String role, Market m, String investStyle) {
        return SystemPrompts.system(forRole(role, m, investStyle), "llm_summary <=200 chars");
    }

    /**
     * 定向追问的**用户消息**：已有报告上下文 + 一个问题。
     *
     * <p>与系统提示词不同，这条消息的正文本身就是这只股票的报告，前缀天然不共享，
     * 所以纪律块追加在末尾（{@link SystemPrompts#user}）。
     */
    public static String followup(String context, String question) {
        String body = PromptMarkdown.load(AnalystPrompts.class, "prompts/followup.md",
            Map.of("context", context == null ? "" : context,
                "question", question == null ? "" : question));
        return SystemPrompts.user(body, "llm_followup_answer <=300 chars");
    }

    // ── 技术面 ──────────────────────────────────────────────

    private static String market(Market m) {
        String label = MarketLabels.marketLabel(m);
        String extra = m == Market.US
            ? "\n- Compare valuation to S&P 500 peers and sector averages"
            : m == Market.HK
              ? "\n- Consider AH premium/discount and Southbound flow"
              : "\n- Consider A-share policy and sector rotation";
        return prompt("analyst-market.md", Map.of("identity", RoleCatalog.STANDARD.identity(AnalystRole.TECHNICAL), "label", label, "extra", extra,
            "analystJson", PromptRules.ANALYST_JSON));
    }

    // ── 基本面（按流派换框架）────────────────────────────────

    private static String fundamentals(Market m, String style) {
        String label = MarketLabels.marketLabel(m);
        String currency = MarketLabels.currencyLabel(m);
        String identity = RoleCatalog.STANDARD.identity(AnalystRole.FUNDAMENTALS);
        return switch (style == null ? "value" : style) {
            case "momentum" -> prompt("analyst-momentum.md", Map.of(
                "identity", identity, "label", label,
                "analystJson", PromptRules.analystJson("<1-2 sentences, catalysts only>")));
            case "garp" -> prompt("analyst-garp.md", Map.of(
                "identity", identity, "label", label, "currency", currency,
                "analystJson", PromptRules.analystJson("<2-3 sentences with PEG and industry context>")));
            default -> prompt("analyst-value.md", Map.of(
                "identity", identity, "label", label,
                "analystJson", PromptRules.analystJson("<2-3 sentences in Chinese, <=200 chars: intrinsic value estimate, margin of safety, catalyst, and position sizing signal>")));
        };
    }

    // ── 情绪 ────────────────────────────────────────────────

    private static String sentiment(Market m) {
        return prompt("analyst-sentiment.md",
            Map.of("identity", RoleCatalog.STANDARD.identity(AnalystRole.SENTIMENT),
            "label", MarketLabels.marketLabel(m), "analystJson", PromptRules.ANALYST_JSON));
    }

    // ── 新闻 ────────────────────────────────────────────────

    private static String news(Market m) {
        return prompt("analyst-news.md", Map.of("identity", RoleCatalog.STANDARD.identity(AnalystRole.NEWS),
            "label", MarketLabels.marketLabel(m), "analystJson", PromptRules.ANALYST_JSON));
    }

    // ── 政策（A 股专用）────────────────────────────────────

    private static String policy() {
        return prompt("analyst-policy.md", Map.of("identity", RoleCatalog.STANDARD.identity(AnalystRole.POLICY),
            "analystJson", PromptRules.ANALYST_JSON));
    }

    // ── 解禁/减持（A 股专用）──────────────────────────────

    private static String lockup() {
        return prompt("analyst-lockup.md", Map.of("identity", RoleCatalog.STANDARD.identity(AnalystRole.LOCKUP),
            "analystJson", PromptRules.ANALYST_JSON));
    }

    // ── 游资/资金流 ─────────────────────────────────────────

    private static String hotMoney() {
        return prompt("analyst-hotmoney.md", Map.of("identity", RoleCatalog.STANDARD.identity(AnalystRole.HOT_MONEY),
            "analystJson", PromptRules.ANALYST_JSON));
    }

    // ── 提取器（不在 7 位分析师之列，但同样是角色说明）────

    /** 催化事件猎手 的整段系统提示词（正文 + 输出纪律 + 字段上限）。 */
    public static String catalyst() {
        return SystemPrompts.system(prompt("analyst-catalyst.md", Map.of("identity", RoleCatalog.STANDARD.identity("stage_catalyst"))),
            "llm_catalyst_summary <=220 chars",
            "llm_catalyst_identified <=4 items", "llm_catalyst_near_term <=120 chars");
    }

    /** 关键假设（短版：完整版解析失败时的兜底） 的整段系统提示词（正文 + 输出纪律 + 字段上限）。 */
    public static String assumptionsShort() {
        return SystemPrompts.system(prompt("analyst-assumptions-short.md", Map.of("identity", RoleCatalog.STANDARD.identity("assumptions"))),
            "each assumption <=120 chars", "max 5 assumptions");
    }

    /** 关键假设（完整版） 的整段系统提示词（正文 + 输出纪律 + 字段上限）。 */
    public static String assumptions() {
        return SystemPrompts.system(prompt("analyst-assumptions.md", Map.of("identity", RoleCatalog.STANDARD.identity("assumptions"))),
            "each assumption <=120 chars", "max 5 assumptions");
    }
}
