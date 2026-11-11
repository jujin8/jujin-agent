package com.jujin.agent.harness.guard;

import com.jujin.agent.runtime.context.KeyFacts;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * **数字接地校验** —— 回答里的具体数字，是不是真的有出处？
 *
 * <h2>为什么必须有</h2>
 * 诊断链路有 QualityGate / CompletenessGate，而**聊天链路什么校验都没有**：
 * 工具挂了、返回空、或者模型压根没调工具，它照样能顺畅地写出
 * "市盈率 32.5 倍、市值 1.8 万亿"。这种回答在界面上与正确回答**长得一模一样** ——
 * 这是金融场景最不能接受的一类错误。
 *
 * <p>这里做的事很窄：把最终正文里的"事实形状"（复用 {@link KeyFacts} 的正则）
 * 与**本轮证据**做差集。不判断语义、不改写答案、不重试 —— 只把"这几个数字我没找到出处"
 * 明确告诉用户与日志。**减法比加法可靠**：它不会误伤正确内容，只会在可疑处加一条脚注。
 *
 * <h2>什么时候跑</h2>
 * 只在**本轮真的调过工具**时跑。纯对话轮次没有"数据来源"这个概念，逐个数字挑刺
 * 只会制造噪声（"复利 10 年 8% 能到 2.16 倍"里的 2.16 是算出来的，不是编的）。
 * 有工具却出现了工具没给出的数字，才是"接地断裂"。
 *
 * <h2>为什么百分比单独计数</h2>
 * 百分比最常见的来源是**推算**（占比、涨幅、仓位），而价格/市值/财务数字几乎只能来自数据源。
 * 所以：任何一个非百分比的可疑数字 → 提示；纯百分比则要 ≥2 个才算可疑。
 * 这条阈值是刻意的保守设置，改它之前先看一批真实回答的误报率。
 */
public final class NumberGrounding {

    /** 证据文本最多抽取多少个事实形状（一轮 8 个工具 × 8k 字符，够用且不会打爆内存）。 */
    private static final int EVIDENCE_TOKENS = 4_000;

    /** 答案里最多检查多少个（超出的多半是长表格，脚注会失控）。 */
    private static final int ANSWER_TOKENS = 400;

    /** 纯百分比的可疑个数达到这个值才提示。 */
    public static final int PERCENT_ONLY_THRESHOLD = 2;

    /**
     * 校验结果。
     *
     * @param ungrounded 在证据里找不到出处的数字（去重、原样）
     * @param checked    答案里检查过的数字个数
     * @param skipped    是否因为"本轮没有工具证据"而跳过
     */
    public record Result(List<String> ungrounded, int checked, boolean skipped) {

        public Result {
            ungrounded = ungrounded == null ? List.of() : List.copyOf(ungrounded);
        }

        public boolean clean() {
            return ungrounded.isEmpty();
        }

        /** 值不值得打扰用户（见类注释里的阈值说明）。 */
        public boolean worthTelling() {
            if (ungrounded.isEmpty()) return false;
            int nonPercent = 0;
            int percent = 0;
            for (String n : ungrounded) {
                if (n.endsWith("%")) percent++;
                else nonPercent++;
            }
            return nonPercent >= 1 || percent >= PERCENT_ONLY_THRESHOLD;
        }
    }

    private NumberGrounding() { }

    /**
     * 校验一段回答。
     *
     * @param answer     最终正文（可空）
     * @param evidence   本轮的工具结果文本（每个工具一条；可空 = 没调工具）
     * @param userMessage 本轮用户原话（用户自己给的数字当然算有出处）
     */
    public static Result check(String answer, List<String> evidence, String userMessage) {
        if (answer == null || answer.isBlank()) return new Result(List.of(), 0, false);
        boolean hasEvidence = evidence != null && evidence.stream().anyMatch(s -> s != null && !s.isBlank());
        if (!hasEvidence) {
            // 没调工具 → 没有"出处"这个概念，跳过（见类注释）
            return new Result(List.of(), 0, true);
        }

        Set<String> known = new LinkedHashSet<>();
        for (String e : evidence) {
            if (e == null || e.isBlank()) continue;
            for (String t : KeyFacts.tokens(e, EVIDENCE_TOKENS)) known.add(normalize(t));
        }
        if (userMessage != null && !userMessage.isBlank()) {
            for (String t : KeyFacts.tokens(userMessage, 200)) known.add(normalize(t));
        }

        var answerTokens = KeyFacts.tokens(answer, ANSWER_TOKENS);
        var missing = new ArrayList<String>();
        var seen = new LinkedHashSet<String>();
        for (String raw : answerTokens) {
            if (!seen.add(raw)) continue;
            if (known.contains(normalize(raw))) continue;
            if (isYear(raw)) continue;              // 2026 这种年份不是数据点
            if (isDate(raw)) continue;              // 日期是口径，不是行情数据（见 isDate）
            if (isTrivial(raw)) continue;            // 1.00 / 100% 这类结构性数字
            missing.add(raw);
        }
        return new Result(missing, answerTokens.size(), false);
    }

    /**
     * 生成给用户看的一行提示（不污染答案正文 —— 由调用方决定放在哪里）。
     *
     * <p>措辞很重要：不能断言"这是编的"（可能是模型自己推算的，而我们看不出来），
     * 但必须说清"这个数我没在数据里找到"。
     */
    public static String note(Result r) {
        if (r == null || r.ungrounded().isEmpty()) return "";
        var shown = r.ungrounded().size() <= 6 ? r.ungrounded()
            : r.ungrounded().subList(0, 6);
        StringBuilder sb = new StringBuilder();
        sb.append("（系统校验）⚠️ 以下数字在本轮工具结果中没有对应来源，"
            + "可能是推算值，也可能是模型自行补充 —— 用于决策前请核对：");
        sb.append(String.join("、", shown));
        if (r.ungrounded().size() > shown.size()) {
            sb.append(" 等 ").append(r.ungrounded().size()).append(" 个");
        }
        return sb.toString();
    }

    /**
     * 把提示挂到正文末尾。
     *
     * <p>用引用块而不是正文段落：它是**元信息**，不该被读成结论的一部分。
     */
    public static String annotate(String answer, Result r) {
        if (answer == null || answer.isBlank()) return answer;
        if (r == null || !r.worthTelling()) return answer;
        String note = note(r);
        if (note.isEmpty()) return answer;
        return answer.stripTrailing() + "\n\n> " + note + "\n";
    }

    // ═══════════════════════════════════════════════════════════
    // 规范化与过滤
    // ═══════════════════════════════════════════════════════════

    /**
     * 比对用的规范化：去掉千分位逗号、全角符号与空格。
     *
     * <p>"1,444.99" 与 "1444.99" 是同一个数，但字面不等 —— 不归一化会把正确回答判成可疑。
     */
    static String normalize(String token) {
        if (token == null) return "";
        return token.strip()
            .replace(",", "").replace("，", "")
            .replace("％", "%")
            .toLowerCase(Locale.ROOT);
    }

    private static final Pattern YEAR = Pattern.compile("^(19|20)\\d{2}$");
    private static final Pattern ISO_DATE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");

    /**
     * ISO 日期不是"数据点"。
     *
     * <p>它是**口径**的一部分：提示词要求每条事实带"截至 YYYY-MM-DD"，而这个日期来自
     * 系统提示里的"今天"，本来就不会出现在工具结果里。实测不排除它，每一轮带日期口径的
     * 正确回答都会多一条"这个数字没有出处"的脚注 —— 误报比漏报更快毁掉用户对校验的信任。
     */
    static boolean isDate(String token) {
        return ISO_DATE.matcher(normalize(token)).matches();
    }

    /** 1900–2099 的裸四位整数按年份处理（不当作数据点）。 */
    static boolean isYear(String token) {
        return YEAR.matcher(token).matches();
    }

    /** 结构性数字：整百百分比、1.00 这类，出现频率高且没有信息量。 */
    static boolean isTrivial(String token) {
        String t = normalize(token);
        if (t.equals("100%") || t.equals("0%") || t.equals("0.00") || t.equals("1.00")) return true;
        // 4 位整数的成交量/金额（如 1200）保留检查，但 0 开头的编号不查
        return t.startsWith("0") && t.length() > 1 && !t.contains(".");
    }

    /** 从一个数字串里取出数值（失败返回 NaN）。 */
    static double value(String token) {
        String t = normalize(token).replace("%", "");
        try {
            return Double.parseDouble(t);
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    /** 判断一段文本里有没有"看起来像数据"的东西（供调用方提前短路）。 */
    public static boolean hasNumbers(String text) {
        if (text == null || text.isBlank()) return false;
        Matcher m = Pattern.compile("\\d").matcher(text);
        return m.find();
    }
}
