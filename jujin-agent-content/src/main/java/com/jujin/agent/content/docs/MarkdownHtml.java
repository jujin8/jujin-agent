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

    /** 来源卡片的最小展示字段（报告 HTML 用；对话侧有自己的 JSON 结构）。 */
    public record SourceCard(String id, String title, String url, String siteName,
                             String publishedAt, String summary) {
        public SourceCard {
            id = id == null ? "" : id;
            title = title == null || title.isBlank() ? id : title;
            url = url == null ? "" : url;
            siteName = siteName == null ? "" : siteName;
            publishedAt = publishedAt == null ? "" : publishedAt;
            summary = summary == null ? "" : summary;
        }
    }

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
            + ".source-card{border:1px solid #eee;border-radius:8px;padding:.65em .8em;margin:.6em 0}"
            + ".source-title{font-weight:600;color:#2457a8;text-decoration:none}"
            + ".source-title:hover{text-decoration:underline}"
            + ".source-meta{color:#888;font-size:.85em;margin-top:.2em}"
            + ".source-summary{color:#444;margin-top:.3em}"
            + "</style></head><body>\n"
            + "<h1>" + escape(title == null ? "分析报告" : title) + "</h1>\n"
            + body + src
            + "</body></html>\n";
    }

    /** 渲染带元数据的来源卡片（报告存档用）。 */
    public static String renderWithCards(String title, String markdown,
                                         java.util.List<SourceCard> sources) {
        String base = render(title, markdown, java.util.List.of());
        if (sources == null || sources.isEmpty()) return base;
        var cards = new StringBuilder("<section class=\"sources\"><h2>来源</h2>\n");
        for (var s : sources) {
            if (s == null) continue;
            cards.append("<article class=\"source-card\">\n");
            if (isHttp(s.url())) {
                cards.append("<a class=\"source-title\" href=\"").append(escape(s.url()))
                    .append("\" rel=\"noreferrer noopener\">").append(escape(s.title()))
                    .append("</a>\n");
            } else {
                cards.append("<div class=\"source-title\">").append(escape(s.title()))
                    .append("</div>\n");
            }
            var meta = new StringBuilder();
            if (!s.siteName().isBlank()) meta.append(escape(s.siteName()));
            if (!s.publishedAt().isBlank()) {
                if (meta.length() > 0) meta.append(" · ");
                meta.append(escape(s.publishedAt()));
            }
            if (meta.length() > 0) {
                cards.append("<div class=\"source-meta\">").append(meta)
                    .append("</div>\n");
            }
            if (!s.summary().isBlank()) {
                cards.append("<div class=\"source-summary\">").append(escape(s.summary()))
                    .append("</div>\n");
            }
            cards.append("</article>\n");
        }
        cards.append("</section>\n");
        int at = base.lastIndexOf("</body>");
        return at < 0 ? base + cards : base.substring(0, at) + cards + base.substring(at);
    }

    private static boolean isHttp(String url) {
        return url != null && (url.startsWith("http://") || url.startsWith("https://"));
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
