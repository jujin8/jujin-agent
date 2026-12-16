package com.jujin.agent.storage.memory;

import com.jujin.agent.config.DataUtils;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 记忆的**纯文本工具** —— 清洗、种类归一、近义判定、切词与匹配。
 *
 * <p>从 {@link AgentMemoryStore} 抽出的原因：这些函数不碰文件、不碰版本、不需要账户，
 * 只回答"这两句话是不是一回事""这个查询该切成哪些词"。写入路径（去重/数字修正）
 * 与检索路径都依赖它们，混在 store 里会让"记忆怎么存"和"中文怎么切词"搅在一个文件。
 *
 * <p>抽出来之后 {@link AgentMemoryStore} 保留同名 public static 委托
 * （{@code clean} / {@code normalizeKind} / {@code kindLabel}）与 {@code KIND_*} 常量，
 * 外部调用方与测试不需要改。
 */
final class MemoryText {

    private MemoryText() {}

    /** 单条正文上限。长了就不是"记得住的事实"，是一段文档。 */
    static final int MAX_TEXT_CHARS = 240;

    /** 合法的记忆种类（未知值一律落成 {@link #KIND_NOTE}，不拒绝写入）。 */
    static final String KIND_PREFERENCE = "preference";
    static final String KIND_FACT = "fact";
    static final String KIND_DECISION = "decision";
    static final String KIND_NOTE = "note";

    /** 单字兜底时忽略的字（虚词、代词、常见动词）。整串/二元组匹配不受影响。 */
    static final String STOP_UNIGRAMS =
        "的了我你他她它们在是有没就都也很太要能会可以这那些个什怎么吗呢吧和与及或对把被让给从到为以于之其而且但如若因为所以用户说过多少最";

    /**
     * 措辞别名 —— **只作用于匹配视图，不改存储正文**。
     *
     * <p>中文没有分词，同一件事的两种说法在二元组上可能完全不重合（"高股息" vs "高分红"）。
     * 这张表刻意很短：它收的是"同一件事的两种常见说法"，不是同义词词典，也不做实体链接。
     * 个股代码↔名称不在存储层解决（那是行情目录的事），改为在**写入侧**要求
     * "名称（代码）"一起写（见 {@code memory_write} 的说明与抽取提示词）——
     * 把 6000 只股票塞进存储层，比漏一次召回更糟。
     */
    private static final Map<String, String> ALIASES = Map.of(
        "不超过", "上限",
        "股息", "分红",
        "回撤", "亏损",
        "止损", "亏损",
        "离场", "亏损");

    /** 中文百分比（"百分之二十" → "20%"）：数字归一的一部分，避免同义数字互相召不回。 */
    private static final Pattern CN_PERCENT = Pattern.compile("百分之([零一二三四五六七八九十百两]+)");

    /**
     * 近义合并的三个门槛（改之前先看 {@code AgentMemoryStoreTest} 里的成对用例）。
     *
     * <p>二元组重叠系数比 Jaccard 更适合"一长一短"（"不碰 ST 股" vs "…包括 *ST…"）；
     * 长度比挡住"短句恰好被长句包含"的极端情况。
     */
    static final double MERGE_OVERLAP = 0.6;
    static final double MERGE_MIN_LENGTH_RATIO = 0.5;
    static final int MERGE_MIN_CHARS = 6;

    /** 数字 token：合并前必须完全一致（20% 与 10% 是两条不同的约束）。 */
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");

    /**
     * 否定标记：存在性必须一致（"碰 ST" 与 "不碰 ST" 是相反的两件事）。
     *
     * <p>用**词**而不是拆成单字：拆字会把"禁<u>止</u>""<u>回</u>避"里的字当成否定词，
     * 于是"止损纪律"被判成否定句，和"亏损 8% 就离场"反而合并不了（实测踩到）。
     */
    private static final List<String> NEGATIONS = List.of(
        "不", "别", "勿", "禁止", "回避", "避免", "拒绝", "没");

    enum TermKind { BIGRAM, UNIGRAM, ASCII }

    record Term(String text, TermKind kind) { }

    // ═══════════════════════════════════════════════════════════
    // 清洗与种类
    // ═══════════════════════════════════════════════════════════

    /** 去掉换行与多余空白，并截断到 {@link #MAX_TEXT_CHARS}。 */
    static String clean(String text) {
        if (text == null) return "";
        String s = text.replace('\r', ' ').replace('\n', ' ').strip()
            .replaceAll("\\s{2,}", " ");
        return s.length() <= MAX_TEXT_CHARS ? s : s.substring(0, MAX_TEXT_CHARS) + "…";
    }

    static String normalizeKind(String kind) {
        if (kind == null) return KIND_NOTE;
        return switch (kind.strip().toLowerCase(Locale.ROOT)) {
            case KIND_PREFERENCE, "偏好" -> KIND_PREFERENCE;
            case KIND_FACT, "事实" -> KIND_FACT;
            case KIND_DECISION, "决策" -> KIND_DECISION;
            default -> KIND_NOTE;
        };
    }

    /** 给模型/界面看的中文标签。 */
    static String kindLabel(String kind) {
        return switch (normalizeKind(kind)) {
            case KIND_PREFERENCE -> "偏好";
            case KIND_FACT -> "事实";
            case KIND_DECISION -> "决策";
            default -> "记录";
        };
    }

    // ═══════════════════════════════════════════════════════════
    // 近义判定：合并 / 数字修正
    // ═══════════════════════════════════════════════════════════

    /**
     * 两条正文是不是**同一件事的两种说法**。
     *
     * <p>判据顺序很重要：
     * <ol>
     *   <li>规范化后完全相同 → 是；</li>
     *   <li>一条是另一条的**展开**（"不碰 ST 股" ⊂ "…包括 *ST…"）→ 是，保留长的那条；</li>
     *   <li><b>数字集合不同 → 不是</b>（20% 与 10% 是两条不同约束）；</li>
     *   <li><b>否定标记不一致 → 不是</b>（"碰 ST" 与 "不碰 ST" 相反）；</li>
     *   <li>最后才看二元组重叠系数与长度比 —— 只对"换个说法"生效。</li>
     * </ol>
     *
     * <p>先挡数字/否定，是因为相似度对"20%"和"10%"几乎一样高（只差一个字），
     * 而这两条合并的后果比漏合并严重得多。
     */
    static boolean nearDuplicate(String a, String b) {
        String x = normalizeForCompare(a);
        String y = normalizeForCompare(b);
        if (x.isEmpty() || y.isEmpty()) return false;
        if (x.equals(y)) return true;
        if (x.length() < 4 || y.length() < 4) return false;
        // 先挡数字/否定，再看包含关系：否则 "不碰 ST" 会把 "碰 ST" 当展开子串并掉（含义相反）。
        if (!numbers(x).equals(numbers(y))) return false;
        if (hasNegation(x) != hasNegation(y)) return false;
        if (x.contains(y) || y.contains(x)) return true;
        if (Math.min(x.length(), y.length()) < MERGE_MIN_CHARS) return false;
        double ratio = (double) Math.min(x.length(), y.length()) / Math.max(x.length(), y.length());
        return ratio >= MERGE_MIN_LENGTH_RATIO && overlap(x, y) >= MERGE_OVERLAP;
    }

    /** 二元组重叠系数 = 交集 / 较短集合大小（对"一长一短"比 Jaccard 稳）。 */
    private static double overlap(String x, String y) {
        var a = bigrams(x);
        var b = bigrams(y);
        if (a.isEmpty() || b.isEmpty()) return 0;
        int inter = 0;
        for (String s : a) if (b.contains(s)) inter++;
        return (double) inter / Math.min(a.size(), b.size());
    }

    private static Set<String> bigrams(String s) {
        var out = new HashSet<String>();
        if (s.length() == 1) {
            out.add(s);
            return out;
        }
        for (int i = 0; i + 2 <= s.length(); i++) out.add(s.substring(i, i + 2));
        return out;
    }

    static Set<String> numbers(String text) {
        var out = new HashSet<String>();
        var m = NUMBER.matcher(text);
        while (m.find()) out.add(m.group());
        return out;
    }

    /** 把数字抹成 {@code #}，用来判断"是不是同一句约束、只改了数值"。 */
    static String maskNumbers(String text) {
        return text == null ? "" : NUMBER.matcher(text).replaceAll("#");
    }

    /**
     * 去掉括号/句末的**变更说明**（"（原 20% 已下调）"、"…，之前是 20%"）。
     *
     * <p>模型写修正时经常把旧值一起写进来："上限为 10%（原 20%）"。不剥掉的话，
     * 新句子里同时有 10 和 20，任何模板/数值比较都会失败，旧约束反而留下来。
     */
    static String stripAnnotations(String text) {
        if (text == null) return "";
        String t = text.replaceAll("[（(][^）)]*[）)]", "");
        t = t.replaceAll("[，,；;]\\s*(原|之前|此前|原本|过去)[^，,；;。]*$", "");
        return t.strip();
    }

    /**
     * 数字修正用的规范化视图：去变更说明 → 去标点空白 → 约束措辞归一。
     *
     * <p>"不超过 20%"、"上限为 20%"、"不高于 20%" 是同一件事的三种写法；
     * 不归一就永远判不出"这是同一句约束"。
     */
    static String canonicalForSupersede(String text) {
        String t = normalizeForCompare(stripAnnotations(text));
        return t.replace("不超过", "上限")
            .replace("不高于", "上限")
            .replace("上限为", "上限")
            .replace("上限是", "上限");
    }

    /** 只有约束类（偏好/决策）才允许"新值覆盖旧值"；事实里的数字可能是并列的标的。 */
    static boolean isConstraintKind(String kind) {
        return KIND_PREFERENCE.equals(kind) || KIND_DECISION.equals(kind);
    }

    private static boolean hasNegation(String text) {
        for (String m : NEGATIONS) {
            if (text.contains(m)) return true;
        }
        return false;
    }

    /** 空白/标点差异不算新记忆 —— "我偏好高股息" 与 "我偏好高股息。" 是同一条。 */
    static String normalizeForCompare(String text) {
        if (text == null) return "";
        // 不要去掉小数点：1.5% 与 15% 是两条不同的约束（旧写法把 "." 一起剥了）
        return text.toLowerCase(Locale.ROOT)
            .replaceAll("[\\s，。、；：！？,!?;:'\"（）()【】\\[\\]]", "");
    }

    // ═══════════════════════════════════════════════════════════
    // 检索：归一化 / 切词 / 匹配
    // ═══════════════════════════════════════════════════════════

    /**
     * 匹配视图的归一化（不改存储正文）。
     *
     * <p>NFKC 收全角、中文百分比转数字、去千分位、别名归并 —— 这几步都只影响"能不能对上"，
     * 不影响展示给用户/模型的原文。
     */
    static String normalizeText(String s) {
        if (s == null || s.isEmpty()) return "";
        String t = Normalizer.normalize(s, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        t = CN_PERCENT.matcher(t).replaceAll(m -> cnPercent(m.group(1)));
        t = t.replaceAll("(?<=\\d)[,，](?=\\d)", "");
        t = t.replaceAll("(?<=\\d)\\s+(?=%)", "");
        for (var e : ALIASES.entrySet()) t = t.replace(e.getKey(), e.getValue());
        return t;
    }

    /** "二十" → "20%"；无法解析时原样加百分号（宁可对不上，也不要抛）。 */
    private static String cnPercent(String cn) {
        int v = cnNumber(cn);
        return v >= 0 ? v + "%" : cn + "%";
    }

    private static int cnNumber(String s) {
        int total = 0;
        int number = 0;
        for (char c : s.toCharArray()) {
            int d = switch (c) {
                case '零' -> 0;
                case '一' -> 1;
                case '二', '两' -> 2;
                case '三' -> 3;
                case '四' -> 4;
                case '五' -> 5;
                case '六' -> 6;
                case '七' -> 7;
                case '八' -> 8;
                case '九' -> 9;
                default -> -1;
            };
            if (d >= 0) { number = d; continue; }
            if (c == '十') { total += (number == 0 ? 1 : number) * 10; number = 0; continue; }
            if (c == '百') { total += (number == 0 ? 1 : number) * 100; number = 0; continue; }
            return -1;
        }
        return total + number;
    }

    /** 切查询：汉字取二元组 + 单字；字母数字串取整串（数字后面的 % 算进 token）。 */
    static List<Term> queryTerms(String q) {
        var out = new ArrayList<Term>();
        var seen = new HashSet<Term>();
        int i = 0;
        while (i < q.length()) {
            char c = q.charAt(i);
            if (DataUtils.isCjk(c)) {
                int j = i;
                while (j < q.length() && DataUtils.isCjk(q.charAt(j))) j++;
                String run = q.substring(i, j);
                if (run.length() == 1) {
                    addTerm(out, seen, new Term(run, TermKind.UNIGRAM));
                } else {
                    for (int k = 0; k + 2 <= run.length(); k++) {
                        addTerm(out, seen, new Term(run.substring(k, k + 2), TermKind.BIGRAM));
                    }
                    for (int k = 0; k < run.length(); k++) {
                        addTerm(out, seen, new Term(run.substring(k, k + 1), TermKind.UNIGRAM));
                    }
                }
                i = j;
            } else if (Character.isLetterOrDigit(c)) {
                int j = i;
                while (j < q.length() && Character.isLetterOrDigit(q.charAt(j)) && !DataUtils.isCjk(q.charAt(j))) j++;
                String tok = q.substring(i, j);
                if (j < q.length() && q.charAt(j) == '%') {
                    tok += "%";
                    j++;
                }
                addTerm(out, seen, new Term(tok, TermKind.ASCII));
                i = j;
            } else {
                i++;
            }
        }
        return List.copyOf(out);
    }

    private static void addTerm(List<Term> out, HashSet<Term> seen, Term t) {
        if (t.text().isEmpty() || !seen.add(t)) return;
        out.add(t);
    }

    /**
     * 词是否出现在文本里。
     *
     * <p>中文按子串；字母数字 token 要求**两端不是字母数字** ——
     * 否则 {@code 5%} 会匹配 {@code 15%}，{@code 600519} 会匹配更长的编号。
     * 数字右侧允许 {@code %}（"20" 可以匹配 "20%"），左侧不允许（"5" 不能匹配 "15%"）。
     */
    static boolean containsTerm(String text, String term) {
        if (text == null || term == null || term.isEmpty()) return false;
        if (DataUtils.isCjk(term.charAt(0))) return text.contains(term);
        int from = 0;
        while ((from = text.indexOf(term, from)) >= 0) {
            int end = from + term.length();
            boolean leftOk = from == 0 || !isAsciiWordPart(text.charAt(from - 1));
            boolean rightOk = end == text.length() || !isAsciiWordPart(text.charAt(end));
            if (leftOk && rightOk) return true;
            from = end;
        }
        return false;
    }

    private static boolean isAsciiWordPart(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '.';
    }
}
