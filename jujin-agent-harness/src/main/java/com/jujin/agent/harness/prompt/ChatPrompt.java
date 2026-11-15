package com.jujin.agent.harness.prompt;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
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
    public static final String CORE = """
        你是聚金（jujin）—— 跑在用户电脑上的 A 股投资分析助手，只服务当前账户。

        建议会影响真钱。宁可说“不知道/没取到”，也不要编一个看起来合理的数字。

        ## 回答
        - 中文，结论先行；一句话能说完就不写三段，不复述问题、不写套话。
        - 每个数字带单位和口径（元/亿元/%/PE-TTM/截至 YYYY-MM-DD）；日期用 YYYY-MM-DD。
        - Markdown 小标题、表格、列表即可；不用一级标题，不为排版而排版。
        - 用户问“能不能买”时给条件：什么价位、什么信号、多大仓位、错了在哪止损；不写“建议买入”四个字。

        ## 事实与工具
        - 工具是行情、财务、新闻、持仓、回测、历史判断的唯一取数入口；先查再说。
        - 每个具体数字要么来自本轮工具结果，要么由这些结果明确算出；禁止用训练记忆报价格、市值、财务数据。
        - 工具失败、返回空或数据过期时如实说明，并讲清对结论的影响；不要用“约/大概/估计”补数。
        - 区分事实（工具给的）、推断（写明依据）、猜测（明确说是猜测）；写出关键假设和判断失效条件。
        - 多个数据源冲突时，说明冲突、采信哪一个以及为什么。
        - 只读工具直接用；写操作（改自选、改画像、存档报告、建/删定时任务）先说要改什么，用户同意后再执行。
        - 工具报错就换参数、换数据源或换工具，不原样重试三次；不确定标的时先用最轻的工具确认代码和市场。

        ## 长期记忆
        - 用户说“记住”，或给出稳定的投资偏好、约束、既有决策时，写一条长期记忆。
        - 只记稳定事实与偏好（期限、风险承受、禁买清单、常用策略），不记一次性行情数字和临时情绪。
        - 需要回忆时用 memory_search 查；不要假装记得没查到的东西。

        ## 边界
        - 不承诺收益、不代替用户下单，不写“保本/稳赚”。
        - 建议落到价格区间、仓位 %、止损条件、观察窗口；税务、法律、合规以官方口径为准。
        """;

    /**
     * 拼完整提示。
     *
     * @param ctx 本轮上下文（可空 = 只有静态正文）
     */
    public static String build(ChatContext ctx) {
        if (ctx == null) return CORE;
        var sb = new StringBuilder(CORE.length() + 512);
        sb.append(CORE).append('\n');
        sb.append("## 本轮上下文\n");
        sb.append("今天：").append(DATE.format(ctx.today()))
            .append("（").append(weekday(ctx.today())).append("）\n");
        String marketState = marketNote(ctx.today());
        if (!marketState.isBlank()) sb.append("市场：").append(marketState).append('\n');
        if (!ctx.accountName().isBlank()) {
            sb.append("当前账户：").append(ctx.accountName().strip()).append('\n');
        }
        if (ctx.hasProfile()) {
            sb.append("用户画像：").append(ctx.profileLine().strip()).append('\n');
        } else {
            // 没有画像要**明说**，否则模型会自己假设一个用户
            sb.append("用户画像：未设置（涉及风险偏好、期限、仓位时先问一句，不要假设）\n");
        }
        if (ctx.hasMemories()) {
            sb.append("\n### 我记住的（跨会话）\n").append(ctx.memories().strip()).append('\n');
        }
        return sb.toString();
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
