package com.jujin.agent.assess;

import com.jujin.agent.assess.core.SearchRouter;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 提示词"预算"—— 三处截断都是实测驱动的：
 * 分析师 prompt 13–16k tokens、observer 87s、辩论 R3 回灌 2.4k 字旧文本。
 *
 * <p>这类优化的风险不在"省不到"，而在**省过头导致契约破损**：
 * 上限写错会让字段被截断成半句，模型补不回来。所以这里钉的是
 * "上限存在且是正数、条数上限生效"，不是"上限的具体数值神圣不可改"。
 */
class PromptBudgetTest {

    /**
     * 搜索条数上限必须存在且合理。
     *
     * <p>注意：`SearchRouter.search()` **本来就有 top-10 截断**，
     * 所以这里加的是"进 prompt 的条数"更严一道闸（10 → 8）。
     * 上一版审计把"没有条数上限"写成结论是**错的** —— 记在这里防止再犯。
     */
    @Test
    void searchCapIsBounded() {
        assertTrue(SearchRouter.MAX_ARTICLES_PER_QUERY >= 5,
            "低于 5 条会让'近期发生了什么'缺料");
        assertTrue(SearchRouter.MAX_ARTICLES_PER_QUERY <= 15,
            "太高等于没上限（实测 13-16k tokens 的主因就在这里）");
    }

    /** format 必须真的截断，并说明"只取了前 N 条"。 */
    @Test
    void formatTruncatesAndSaysSo() {
        var articles = new java.util.ArrayList<com.jujin.agent.storage.model.NewsArticle>();
        for (int i = 0; i < 40; i++) {
            articles.add(new com.jujin.agent.storage.model.NewsArticle("标题" + i, "摘要" + i,
                "源", java.time.LocalDate.of(2024, 6, 3), ""));
        }
        var result = new SearchRouter.SearchResult(articles, 40, 40, 40);
        String out = SearchRouter.format(result);

        long lines = out.lines().filter(l -> l.matches("^\\d+\\..*")).count();
        assertEquals(SearchRouter.MAX_ARTICLES_PER_QUERY, lines, "条数必须按上限截断");
        assertTrue(out.contains("本次取前 " + SearchRouter.MAX_ARTICLES_PER_QUERY + " 条"),
            "必须明说截断，否则读的人以为这就是全部: " + out);
    }
}
