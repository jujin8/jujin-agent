package com.jujin.agent.runtime.context;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从一段文本里挑出**不能丢的那几个字**：代码、价格、百分比、日期。
 *
 * <h2>为什么需要</h2>
 * 压缩的三档降级都会"丢掉一段内容"：折叠只保首尾、折组只留工具名、丢组整段消失。
 * 对股票分析来说，丢掉散文无所谓，**丢掉 1444.99 就全错了**。
 * 所以每一处丢弃前都先问一句：这段里有哪些数字/代码是后面可能还要用的。
 *
 * <h2>它是启发式，不是理解</h2>
 * 只认形状（6 位代码、带两位以上的小数、百分比、ISO 日期、4 位以上的整数），
 * 不判断语义。所以：宁可多留几个（上限拦着），也不要漏 —— 漏一个数字的代价远大于多留十个。
 * 反过来，抽取出来的东西**只用于"被丢弃处"**，不会被塞进正常文本里污染上下文。
 */
public final class KeyFacts {

    private KeyFacts() { }

    /** 最多保留几项（再多就变成一份新上下文了）。 */
    public static final int MAX_ITEMS = 12;
    /** 单项最长（长的多半是误匹配）。 */
    private static final int MAX_ITEM_CHARS = 24;
    /** 拼出来的整行上限。 */
    private static final int MAX_TOTAL_CHARS = 220;

    /** 顺序：先代码与日期（最有辨识度），再价格百分比，最后大整数。 */
    private static final List<Pattern> PATTERNS = List.of(
        Pattern.compile("(?<![\\d.])\\d{4}-\\d{2}-\\d{2}(?![\\d.])"),     // 2026-10-30
        Pattern.compile("(?<!\\d)\\d{6}(?!\\d)"),                          // 600519
        Pattern.compile("\\d+(?:\\.\\d+)?%"),                             // 30% / 12.34%
        Pattern.compile("\\d+\\.\\d{2,}"),                                 // 1444.99
        Pattern.compile("(?<![\\d.])\\d{4,}(?![\\d.])")                    // 1332
    );

    /**
     * 抽取要点，按出现顺序去重。
     *
     * @param text     待抽取文本（可空）
     * @param maxItems 最多几项（&lt;=0 用 {@link #MAX_ITEMS}）
     * @return 形如 {@code "600519、1444.99、30%"}；没有要点时返回空串
     */
    public static String extract(String text, int maxItems) {
        var seen = tokens(text, maxItems);
        if (seen.isEmpty()) return "";
        var sb = new StringBuilder();
        for (String s : seen) {
            if (sb.length() + s.length() + 1 > MAX_TOTAL_CHARS) break;
            if (sb.length() > 0) sb.append('、');
            sb.append(s);
        }
        return sb.toString();
    }

    /**
     * 抽出文本里的"事实形状"清单（去重、按 {@link #PATTERNS} 的优先级排序）。
     *
     * <p>与 {@link #extract} 的区别：那个是**给人读的一行摘要**（有总长度上限），
     * 这个是**给程序比对的集合**（逐个返回，便于做"答案里的数字在不在证据里"）。
     * 两者共用同一组正则 —— 判据只有一份，否则"压缩时算事实"和"校验时算事实"
     * 迟早会对不上。
     *
     * @param maxItems 最多几项（&le;0 用 {@link #MAX_ITEMS}；比对场景可以给大一些）
     */
    public static List<String> tokens(String text, int maxItems) {
        if (text == null || text.isEmpty()) return List.of();
        int cap = maxItems > 0 ? maxItems : MAX_ITEMS;
        var seen = new LinkedHashSet<String>();
        for (var p : PATTERNS) {
            Matcher m = p.matcher(text);
            while (m.find() && seen.size() < cap) {
                String hit = m.group();
                if (hit.length() <= MAX_ITEM_CHARS) seen.add(hit);
            }
            if (seen.size() >= cap) break;
        }
        return List.copyOf(seen);
    }

    /** 文本里是否含有任何"不能丢"的东西（用于决定要不要保留一行）。 */
    public static boolean any(String text) {
        return !extract(text, 1).isEmpty();
    }

    /** 给一段被压缩的内容生成一行"要点"说明（没有要点就返回 null）。 */
    public static String line(String what, String text) {
        String facts = extract(text, MAX_ITEMS);
        return facts.isEmpty() ? null : "[" + what + "；要点：" + facts + "]";
    }

    /** 顺序保留的前提下去重（供调用方合并多个片段时用）。 */
    public static List<String> dedupe(List<String> items) {
        return new ArrayList<>(new LinkedHashSet<>(items));
    }
}
