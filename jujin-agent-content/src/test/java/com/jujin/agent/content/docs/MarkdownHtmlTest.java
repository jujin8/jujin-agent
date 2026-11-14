package com.jujin.agent.content.docs;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MarkdownHtmlTest {

    @Test
    void rendersSourceCardsWithLinkSiteDateAndSummary() {
        var html = MarkdownHtml.renderWithCards("报告", "正文",
            List.of(new MarkdownHtml.SourceCard("WEB:https://a.example/x", "来源标题",
                "https://a.example/x", "a.example", "2026-11-10", "来源摘要")));

        assertTrue(html.contains("source-card"), html);
        assertTrue(html.contains("来源标题"));
        assertTrue(html.contains("https://a.example/x"));
        assertTrue(html.contains("a.example"));
        assertTrue(html.contains("2026-11-10"));
        assertTrue(html.contains("来源摘要"));
    }

    @Test
    void sourceCardWithoutHttpUrlHasNoLink() {
        var html = MarkdownHtml.renderWithCards("报告", "正文",
            List.of(new MarkdownHtml.SourceCard("UPLOAD:abc", "文件来源", "", "", "", "")));

        assertTrue(html.contains("文件来源"));
        assertFalse(html.contains("<a class=\"source-title\""), html);
    }
}
