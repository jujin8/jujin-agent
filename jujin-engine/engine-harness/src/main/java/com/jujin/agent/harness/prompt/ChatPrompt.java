package com.jujin.agent.harness.prompt;

import com.jujin.agent.runtime.prompt.PromptMarkdown;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Locale;

/**
 * 对话侧的系统提示 —— **静态正文 + 动态上下文**两段，顺序不能换。
 *
 * <h2>为什么之前是空白的</h2>
 * 诊断侧有 {@code assess/render} 一整套（PromptRules / SystemPrompts / 17 处装配 + 断言），
 * 而聊天侧只有一句"你是 A 股投资分析助手"。后果不是"回答不好"这么轻：
 * <ol>
 *   <li><b>模型不知道今天几号</b> —— "最近一个月"只能靠猜，算出来的区间是错的；</li>
 *   <li><b>模型不知道用户是谁</b> —— 保守型用户也会收到满仓建议；</li>
 *   <li><b>没有输出纪律</b> —— 数字不带口径、结论埋在第三段、失败的工具结果被"大概"补上；</li>
 *   <li><b>没有取数纪律</b> —— 不查工具直接凭训练记忆报价格，而这在本项目里是最危险的一种"看起来正常"。</li>
 * </ol>
 *
 * <h2>为什么静态在前</h2>
 * 正文从第 0 个字符必须稳定，否则提示词缓存永远不命中（{@code check-packages} ⑨
 * 记着这条：分析师曾因此只有 1–7% 命中率）。所以：规则全文在前，
 * "今天 / 账户 / 画像 / 记忆"统一追加在最后 —— 变化的东西只污染尾巴。
 *
 * <h2>为什么写这么长</h2>
 * 每一条都对应一类**真实错误**，不是文风偏好。删之前先问：
 * 删掉它，模型会怎么错？答不上来才删。
 */
public final class ChatPrompt {

    private ChatPrompt() { }

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /**
     * 静态正文 —— **改这句话就是改产品行为**。
     *
     * <p>顺序按"角色 → 说话 → 取数 → 判断 → 边界"排：越靠前权重越高，
     * 而模型最先丢的是中间段（所以最要命的"不许编数字"放在取数纪律的第一条）。
     */
    public static final String CORE = PromptMarkdown.load(
        ChatPrompt.class, "prompts/chat-core.md");

    /**
     * 拼完整提示。
     *
     * @param ctx 本轮上下文（可空 = 只有静态正文）
     */
    public static String build(ChatContext ctx) {
        return build(ctx, "");
    }

    /**
     * 带跨轮工具台账的完整提示。
     *
     * @param toolLedger 已渲染的“摘要 + evidenceId”台账；空串 = 不注入
     */
    public static String build(ChatContext ctx, String toolLedger) {
        return build(ctx, toolLedger, "");
    }

    /**
     * 带跨轮工具台账 + 证据卡片的完整提示。
     *
     * @param evidence 已渲染的跨轮证据卡片（[E#] + 来源）；空串 = 不注入
     */
    public static String build(ChatContext ctx, String toolLedger, String evidence) {
        if (ctx == null) return CORE;
        var context = new StringBuilder("## 本轮上下文\n");
        context.append("今天：").append(DATE.format(ctx.today()))
            .append("（").append(weekday(ctx.today())).append("）\n");
        String marketState = marketNote(ctx.today());
        if (!marketState.isBlank()) context.append("市场：").append(marketState).append('\n');
        if (!ctx.accountName().isBlank()) {
            context.append("当前账户：").append(ctx.accountName().strip()).append('\n');
        }
        if (ctx.hasProfile()) {
            context.append("用户画像：").append(ctx.profileLine().strip()).append('\n');
        } else {
            // 没有画像要**明说**，否则模型会自己假设一个用户
            context.append("用户画像：未设置（涉及风险偏好、期限、仓位时先问一句，不要假设）\n");
        }

        var sections = new ArrayList<PromptSection>();
        sections.add(new PromptSection("context", 0, context.toString()));
        if (evidence != null && !evidence.isBlank()) {
            sections.add(new PromptSection("evidence", 4, evidence.strip()));
        }
        if (toolLedger != null && !toolLedger.isBlank()) {
            sections.add(new PromptSection("tool-ledger", 5, toolLedger));
        }
        if (ctx.hasMemories()) {
            sections.add(new PromptSection("memories", 10,
                "### 我记住的（跨会话）\n" + ctx.memories().strip()));
        }
        return PromptSections.assemble(CORE, sections);
    }

    static String weekday(LocalDate d) {
        if (d == null) return "";
        return switch (d.getDayOfWeek()) {
            case MONDAY -> "周一";
            case TUESDAY -> "周二";
            case WEDNESDAY -> "周三";
            case THURSDAY -> "周四";
            case FRIDAY -> "周五";
            case SATURDAY -> "周六";
            case SUNDAY -> "周日";
        };
    }

    /** 周末休市提示 —— 避免"今天盘中"这类说法在周六出现；法定节假日由行情日历另行标注。 */
    public static String marketNote(LocalDate d) {
        if (d == null) return "";
        var w = d.getDayOfWeek();
        boolean weekend = w == java.time.DayOfWeek.SATURDAY || w == java.time.DayOfWeek.SUNDAY;
        return weekend ? "（周末休市，最新行情为上一交易日收盘）" : "";
    }

    /** 供测试/诊断用：静态正文的字符数（预算推导要用它）。 */
    public static int coreChars() {
        return CORE.length();
    }

    /** 规范化空白（提示词里不出现 Windows 换行）。 */
    static String tidy(String s) {
        return s == null ? "" : s.replace("\r\n", "\n").strip();
    }
}
