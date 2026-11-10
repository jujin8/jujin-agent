package com.jujin.agent.cli;

import org.jline.utils.WCWidth;

import java.util.ArrayList;
import java.util.List;

/**
 * 终端里的 Markdown 渲染 —— **按整行渲染**，不追求逐 token 重排。
 *
 * <h2>为什么按行而不是按 token</h2>
 * 流式增量会切在语法中间（`**毛利` 要等后面的 `**` 才知道该加粗），逐 token 渲染必然出错；
 * 表格的列宽还要看完整块。按行渲染天然避开这两件事：一行到齐才处理，
 * 表格整块缓存到它结束。
 *
 * <p>代价是正文"逐行出现"而不是逐字蹦 —— 可以接受：TUI 里 `⚙ tool`、`思考中…`
 * 已经在提供"它在动"的信号。
 *
 * <h2>中文宽度</h2>
 * 宽度一律用 {@link WCWidth#wcwidth(int)} 算**显示宽度**，不是 {@code String.length()}。
 * 用字符数算的话，`| 茅台 | 1444.99 |` 和 `| 贵州茅台 | 5 |` 两张表一定歪。
 *
 * <h2>不用 ANSI 时</h2>
 * {@code ansi=false}（非 TTY / {@code TERM=dumb} / {@code NO_COLOR}）→ 输出**纯文本**：
 * 标记去掉、版式照旧。这条必须有：输出被重定向到文件时，混进转义序列就是脏数据。
 */
public final class MarkdownRenderer {

    private final int width;
    private final boolean ansi;

    /** 还没等到换行的半行。 */
    private final StringBuilder partial = new StringBuilder();
    /** 是否在围栏代码块里，以及在哪个语言里。 */
    private boolean inFence;
    /** 表格缓冲：到表格结束才一起对齐输出。 */
    private final List<String> tableRows = new ArrayList<>();

    public MarkdownRenderer(int width, boolean ansi) {
        this.width = Math.max(20, width);
        this.ansi = ansi;
    }

    /** 喂一段增量，返回**可以立刻打印的完整行**（不含换行符）。 */
    public List<String> feed(String delta) {
        var out = new ArrayList<String>();
        if (delta == null || delta.isEmpty()) return out;
        for (int i = 0; i < delta.length(); i++) {
            char c = delta.charAt(i);
            if (c == '\n') {
                out.addAll(line(partial.toString()));
                partial.setLength(0);
            } else if (c != '\r') {
                partial.append(c);
            }
        }
        return out;
    }

    /** 收尾：把半行和未输出的表格块一起吐出来。 */
    public List<String> flush() {
        var out = new ArrayList<String>();
        if (partial.length() > 0) {
            out.addAll(line(partial.toString()));
            partial.setLength(0);
        }
        out.addAll(drainTable());
        if (inFence) {
            inFence = false;      // 流断了（模型没写完围栏）也要收口，否则后面全被当代码
        }
        return out;
    }

    // ── 单行处理 ────────────────────────────────────────────

    private List<String> line(String raw) {
        String line = raw.replace("\t", "    ");
        var out = new ArrayList<String>();

        if (inFence) {
            if (line.strip().startsWith("```")) {
                inFence = false;
                return out;
            }
            out.add(ansi ? style("  " + line, "faint") : "  " + line);
            return out;
        }
        if (line.strip().startsWith("```")) {
            out.addAll(drainTable());
            inFence = true;
            return out;
        }
        if (isTableRow(line)) {
            tableRows.add(line);
            return out;
        }
        out.addAll(drainTable());

        String s = line.strip();
        if (s.isEmpty()) {
            out.add("");
            return out;
        }
        if (s.matches("^(-{3,}|\\*{3,}|_{3,})$")) {         // 分隔线
            out.add(repeat('─', width));
            return out;
        }
        var h = java.util.regex.Pattern.compile("^(#{1,6})\\s+(.*)$").matcher(s);
        if (h.matches()) {                                   // 标题
            out.addAll(wrap(inline(h.group(2)).styled().strip(), ansi ? "bold" : null, 0));
            return out;
        }
        var q = java.util.regex.Pattern.compile("^>\\s?(.*)$").matcher(s);
        if (q.matches()) {                                   // 引用
            // 折行宽度要扣掉前缀，否则整行超宽、终端自己硬折，把词切开
            for (var l : wrap(inline(q.group(1)).plain().strip(), null, 2)) {
                out.add(ansi ? style("│ " + l, "faint") : "│ " + l);
            }
            return out;
        }
        var li = java.util.regex.Pattern.compile("^(\\s*)([-*+]|\\d+\\.)\\s+(.*)$").matcher(line);
        if (li.matches()) {                                  // 列表
            String bullet = li.group(2).matches("\\d+\\.") ? li.group(2) + " " : "• ";
            String indent = li.group(1);
            String prefix = indent + bullet;
            // 续行只缩进、**不重复编号/圆点** —— 否则换行后的那句看起来像新的一条
            String hang = " ".repeat(MarkdownRenderer.displayWidth(prefix));
            boolean first = true;
            for (var l : wrap(inline(li.group(3)).styled(), null, MarkdownRenderer.displayWidth(prefix))) {
                out.add(first ? prefix + l : hang + l);
                first = false;
            }
            return out;
        }
        out.addAll(wrap(inline(s).styled(), null, 0));       // 普通段落
        return out;
    }

    private boolean isTableRow(String line) {
        String s = line.strip();
        return s.length() >= 2 && s.startsWith("|") && s.endsWith("|");
    }

    // ── 表格 ────────────────────────────────────────────────

    private List<String> drainTable() {
        if (tableRows.isEmpty()) return List.of();
        var out = new ArrayList<String>();
        var rows = new ArrayList<List<String>>();
        for (var r : tableRows) {
            var cells = new ArrayList<String>();
            for (var c : r.strip().replaceAll("^\\|", "").replaceAll("\\|$", "").split("\\|", -1)) {
                cells.add(c.strip());
            }
            rows.add(cells);
        }
        tableRows.clear();
        if (rows.isEmpty()) return out;

        // 分隔行（|---|:--:|）不显示，但它后面的行是正文
        var body = new ArrayList<List<String>>();
        for (var r : rows) {
            boolean sep = r.stream().allMatch(c -> c.matches("^:?-{2,}:?$"));
            if (!sep) body.add(r);
        }
        if (body.isEmpty()) return out;

        int cols = body.stream().mapToInt(List::size).max().orElse(0);
        var widths = new int[cols];
        for (var r : body) {
            for (int i = 0; i < r.size(); i++) {
                widths[i] = Math.max(widths[i], displayWidth(inline(r.get(i)).plain()));
            }
        }
        shrinkToFit(widths);

        for (int ri = 0; ri < body.size(); ri++) {
            var r = body.get(ri);
            var sb = new StringBuilder();
            for (int i = 0; i < cols; i++) {
                String cell = i < r.size() ? inline(r.get(i)).plain() : "";
                cell = fit(cell, widths[i]);
                sb.append(cell);
                if (i < cols - 1) sb.append("  ");
            }
            String line = sb.toString().stripTrailing();
            if (ri == 0) {                                   // 表头加粗 + 下划线
                out.add(ansi ? style(line, "bold") : line);
                out.add(repeat('─', Math.min(width, displayWidth(line))));
            } else {
                out.add(line);
            }
        }
        return out;
    }

    /** 表格总宽超了就先按比例缩最宽的几列，保证不出屏。 */
    private void shrinkToFit(int[] widths) {
        int gap = 2 * (widths.length - 1);
        int total = gap;
        for (int w : widths) total += w;
        while (total > width) {
            int widest = 0;
            for (int i = 1; i < widths.length; i++) if (widths[i] > widths[widest]) widest = i;
            if (widths[widest] <= 6) break;
            widths[widest]--;
            total--;
        }
    }

    private static String fit(String s, int w) {
        if (displayWidth(s) <= w) return s + " ".repeat(w - displayWidth(s));
        var sb = new StringBuilder();
        int used = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            int cw = Math.max(0, WCWidth.wcwidth(cp));
            if (used + cw > w - 1) break;
            sb.appendCodePoint(cp);
            used += cw;
            i += Character.charCount(cp);
        }
        return sb + "…";
    }

    // ── 行内样式 ────────────────────────────────────────────

    /**
     * 一段行内文本：既有给终端看的（带 ANSI），也有纯文本（算宽度、无 ANSI 输出）。
     *
     * <p>两者必须一起产生：宽度要按**去掉标记后**的文本来算，否则
     * `**1444.99**` 会被算成 12 宽而不是 7 宽，表格必歪。
     */
    private record Inline(String styled, String plain) { }

    private Inline inline(String raw) {
        String s = raw;
        var plain = new StringBuilder();
        var out = new StringBuilder();

        // 链接：[文字](url) → 文字 + 暗色的 url
        s = java.util.regex.Pattern.compile("\\[([^\\]]+)]\\(([^)]+)\\)")
            .matcher(s).replaceAll("$1（$2）");

        int i = 0;
        while (i < s.length()) {
            if (s.startsWith("**", i) || s.startsWith("__", i)) {
                int end = s.indexOf(s.substring(i, i + 2), i + 2);
                if (end > i + 2) {                       // 成对的才算加粗
                    String inner = s.substring(i + 2, end);
                    plain.append(inner);
                    out.append(ansi ? "\u001b[1m" + inner + "\u001b[0m" : inner);
                    i = end + 2;
                    continue;
                }
                i += 2;                                   // 落单的标记直接丢掉，不显示 `**`
                continue;
            }
            if (s.charAt(i) == '`') {
                int end = s.indexOf('`', i + 1);
                if (end > i + 1) {
                    String inner = s.substring(i + 1, end);
                    plain.append(inner);
                    out.append(ansi ? "\u001b[7m " + inner + " \u001b[0m" : inner);
                    i = end + 1;
                    continue;
                }
                i++;
                continue;
            }
            if (s.startsWith("*", i) && i + 1 < s.length() && !Character.isWhitespace(s.charAt(i + 1))) {
                int end = s.indexOf('*', i + 1);
                if (end > i + 1) {
                    String inner = s.substring(i + 1, end);
                    plain.append(inner);
                    out.append(ansi ? "\u001b[3m" + inner + "\u001b[0m" : inner);
                    i = end + 1;
                    continue;
                }
            }
            plain.append(s.charAt(i));
            out.append(s.charAt(i));
            i++;
        }
        return new Inline(out.toString(), plain.toString());
    }

    // ── 折行 ────────────────────────────────────────────────

    /** 按**显示宽度**折行；ANSI 序列零宽，不计入。中文没有空格，允许任意处断开。 */
    private List<String> wrap(String text, String styleName, int prefixWidth) {
        var out = new ArrayList<String>();
        var cur = new StringBuilder();
        int used = 0;
        int i = 0;
        while (i < text.length()) {
            if (text.charAt(i) == '\u001b') {                 // 整段 ANSI 原样带上，且不占宽
                int end = text.indexOf('m', i);
                if (end < 0) end = text.length() - 1;
                cur.append(text, i, end + 1);
                i = end + 1;
                continue;
            }
            int cp = text.codePointAt(i);
            int cw = Math.max(0, WCWidth.wcwidth(cp));
            if (used + cw > width - prefixWidth && used > 0) {
                out.add(style(cur.toString(), styleName));
                cur.setLength(0);
                used = 0;
            }
            cur.appendCodePoint(cp);
            used += cw;
            i += Character.charCount(cp);
        }
        if (cur.length() > 0) out.add(style(cur.toString(), styleName));
        if (out.isEmpty()) out.add("");
        return out;
    }

    private String style(String text, String name) {
        if (!ansi || text == null || text.isEmpty() || name == null) return text;
        return switch (name) {
            case "bold" -> "\u001b[1m" + text + "\u001b[0m";
            case "faint" -> "\u001b[2m" + text + "\u001b[0m";
            default -> text;
        };
    }

    /** 显示宽度（中文占 2）。 */
    public static int displayWidth(String s) {
        int w = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            if (cp == '\u001b') {                            // 跳过 ANSI
                int end = s.indexOf('m', i);
                i = end < 0 ? s.length() : end + 1;
                continue;
            }
            w += Math.max(0, WCWidth.wcwidth(cp));
            i += Character.charCount(cp);
        }
        return w;
    }

    private static String repeat(char c, int n) {
        return String.valueOf(c).repeat(Math.max(0, n));
    }
}
