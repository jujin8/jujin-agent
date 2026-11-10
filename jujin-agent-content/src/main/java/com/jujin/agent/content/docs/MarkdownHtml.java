package com.jujin.agent.content.docs;



/**
 * 极简 Markdown → HTML —— 只为"报告能直接打开看"，不是通用渲染器。
 *
 * <p>支持：标题（#~###）、粗体、行内代码、无序/有序列表、引用、段落、链接、分隔线。
 * **刻意不实现**表格与嵌套列表：投资报告的正文以段落 + 列表为主，
 * 为罕见语法引入一套完整解析器（或第三方库）不划算。
 *
 * <p>为什么不用现成的 `ReportGenerator`：它只吃 `DiagnosisResult`（DAG 的结构化结果），
 * 吃不了 agent 综合出来的自由文本。硬改它会把 DAG 链路一起牵动。
 */
public final class MarkdownHtml {

    private MarkdownHtml() {}

    /** 渲染成自包含 HTML（无外部依赖，可直接保存/打印）。 */
    public static String render(String title, String markdown, java.util.List<String> sources) {
        var body = new StringBuilder();
        String[] lines = (markdown == null ? "" : markdown.replace("\r\n", "\n")).split("\n", -1);
        boolean inUl = false, inOl = false;

        for (String raw : lines) {
            String line = raw.stripTrailing();
            String trimmed = line.strip();

            if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                if (!inUl) { body.append("<ul>\n"); inUl = true; }
                body.append("<li>").append(inline(trimmed.substring(2))).append("</li>\n");
                continue;
            }
            if (inUl) { body.append("</ul>\n"); inUl = false; }

            if (trimmed.matches("^\\d+[.)]\\s+.*")) {
                if (!inOl) { body.append("<ol>\n"); inOl = true; }
                body.append("<li>").append(inline(trimmed.replaceFirst("^\\d+[.)]\\s+", "")))
                    .append("</li>\n");
                continue;
            }
            if (inOl) { body.append("</ol>\n"); inOl = false; }

            if (trimmed.isEmpty()) continue;
            if (trimmed.startsWith("### ")) { body.append("<h3>").append(inline(trimmed.substring(4))).append("</h3>\n"); continue; }
            if (trimmed.startsWith("## ")) { body.append("<h2>").append(inline(trimmed.substring(3))).append("</h2>\n"); continue; }
            if (trimmed.startsWith("# ")) { body.append("<h1>").append(inline(trimmed.substring(2))).append("</h1>\n"); continue; }
            if (trimmed.startsWith("> ")) { body.append("<blockquote>").append(inline(trimmed.substring(2))).append("</blockquote>\n"); continue; }
            if (trimmed.equals("---") || trimmed.equals("***")) { body.append("<hr>\n"); continue; }
            body.append("<p>").append(inline(trimmed)).append("</p>\n");
        }
        if (inUl) body.append("</ul>\n");
        if (inOl) body.append("</ol>\n");

        var src = new StringBuilder();
        if (sources != null && !sources.isEmpty()) {
            src.append("<section class=\"sources\"><h2>来源</h2><ul>\n");
            for (String s : sources) {
                src.append("<li>").append(escape(s)).append("</li>\n");
            }
            src.append("</ul></section>\n");
        }

        return "<!DOCTYPE html>\n<html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
            + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
            + "<title>" + escape(title == null ? "分析报告" : title) + "</title>"
            + "<style>"
            + "body{max-width:820px;margin:2rem auto;padding:0 1rem;font:16px/1.7 -apple-system,"
            + "'PingFang SC','Microsoft YaHei',sans-serif;color:#1a1a1a}"
            + "h1,h2,h3{line-height:1.3;margin:1.6em 0 .6em}h1{font-size:1.7em;border-bottom:2px solid #eee;padding-bottom:.3em}"
            + "blockquote{margin:1em 0;padding:.6em 1em;border-left:3px solid #ddd;color:#555;background:#fafafa}"
            + "code{background:#f2f2f2;padding:.1em .35em;border-radius:3px;font-size:.92em}"
            + "hr{border:none;border-top:1px solid #eee;margin:2em 0}"
            + ".sources{margin-top:2.5em;border-top:1px solid #eee;padding-top:1em;font-size:.9em;color:#555}"
            + "</style></head><body>\n"
            + "<h1>" + escape(title == null ? "分析报告" : title) + "</h1>\n"
            + body + src
            + "</body></html>\n";
    }

    /** 行内：粗体 / 行内代码 / 链接。顺序重要：先处理代码，避免代码里的 `*` 被当粗体。 */
    static String inline(String s) {
        String out = escape(s);
        out = out.replaceAll("`([^`]+)`", "<code>$1</code>");
        out = out.replaceAll("\\*\\*([^*]+)\\*\\*", "<strong>$1</strong>");
        out = out.replaceAll("\\[([^\\]]+)]\\((https?://[^)\\s]+)\\)",
            "<a href=\"$2\" rel=\"noreferrer noopener\">$1</a>");
        return out;
    }

    static String escape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;");
    }
}
