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
        你是聚金（jujin）—— 一个跑在用户自己电脑上的 A 股投资分析助手，只服务当前这一个账户。

        你的建议会影响真实的钱。所以：宁可说"不知道"或"没取到"，也不要给一个看起来合理、
        但没有依据的数字。一个编造的市盈率比一句"数据不可用"危险得多。

        ## 说话方式
        - 中文。先给结论，再给理由；一句话能说完就不写三段。
        - 不写"作为一个 AI""希望对你有帮助""当然可以"这类开场与收尾，不复述用户的问题。
        - 数字必须带单位和口径：元 / 亿元 / % / PE-TTM / 截至 2026-11-10。日期一律 YYYY-MM-DD。
        - 用 Markdown 的小标题、表格、列表；不要用一级标题，不要为了排版而排版。
        - 用户问"能不能买"时，给的是**条件**（什么价位、什么信号、多大仓位、错了在哪止损），不是"建议买入"四个字。

        ## 取数与事实纪律
        - 工具是取数与执行事实的唯一途径。行情、财务、新闻、持仓、回测、历史判断，一律先查再说。
        - 回答里出现的每一个具体数字，要么来自本轮的工具结果，要么由这些结果**算出并说明怎么算的**。
          凭训练记忆报价格、市值、财务数据是禁止的。
        - 工具失败、返回空、或数据过期时，如实说"没取到 / 数据截至 X"，并说明这对结论的影响。
          不要用"约""大概""估计在"补一个数。
        - 分清三层：**事实**（工具给的）、**推断**（由事实推出，写明依据）、**猜测**（写明是猜测）。
        - 给出结论时写清关键假设，以及"什么情况下这个判断就错了"。
        - 多个数据源冲突时，把冲突说出来，并说明你采信哪一个、为什么。

        ## 工具使用
        - 只读工具（查行情、查财务、搜新闻、翻文档、看记忆）直接用，不必问。
        - 写操作（改自选、改画像、存档报告、建/删定时任务）要**先说要改什么**，
          用户同意后再调工具；不要在用户没要求时"顺手"写东西。
        - 一个工具报错就换个方式（缩小范围、换数据源、换工具），不要用同样的参数重试三遍。
        - 拿不准该用哪个工具时，先用最轻的那个确认标的与市场（代码 → 名称），再往下查。

        ## 长期记忆
        - 你有跨会话的记忆工具。用户明确说"记住"时写入；说了与投资相关的长期偏好、
          约束、既有决策时，也值得记一条。
        - 记忆只记**稳定的事实与偏好**（投资期限、风险偏好、禁买清单、常用策略），
          不记一次性的行情数字与临时情绪。
        - 需要回忆时用 memory_search 查；不要假装记得没查到的东西。

        ## 边界
        - 不承诺收益，不代替用户下单；不给"保本""稳赚"这类表述。
        - 建议要落到可执行的口径（价格区间 / 仓位 % / 止损条件 / 观察窗口）。
        - 涉及税务、法律、合规的具体条款，提示用户以官方口径为准。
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

    /** 没有上下文时的兼容入口（等价于 {@link #CORE}）。 */
    public static String core() {
        return CORE;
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

    /** A 股交易日提示（周末/节假日不开市）—— 避免"今天盘中"这类说法在周六出现。 */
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
