package com.jujin.agent.assess;

import com.jujin.agent.assess.analyst.AnalystBase;
import com.jujin.agent.storage.model.DataItem;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 分析师**输入预算** —— 实测分析师 prompt 13–16k tokens、占全诊断 63%。
 *
 * <p>风险不在"省不到"，而在**裁掉了该留的**：如果只按顺序砍，会把高可信度的官方公告
 * 砍掉、留下门户转载。所以这里钉的是"按可信度优先保留"，不只是"条数变少"。
 */
class InputBudgetTest {

    private static DataItem item(String src, int cred, String content) {
        return new DataItem(com.jujin.agent.storage.model.DataCategory.NEWS, "news", src, cred,
            java.time.Instant.parse("2024-06-03T00:00:00Z"), null, content);
    }

    /** 条数按预算截断。 */
    @Test
    void capsItemCount() {
        var items = new ArrayList<DataItem>();
        for (int i = 0; i < 40; i++) items.add(item("src" + i, 5, "内容" + i));
        assertEquals(AnalystBase.MAX_ITEMS_PER_ANALYST, AnalystBase.budget(items).size());
    }

    /** **按可信度优先**保留 —— 而不是按到达顺序（否则会砍掉官方公告留住转载）。 */
    @Test
    void keepsHighestCredibilityFirst() {
        var items = new ArrayList<DataItem>();
        for (int i = 0; i < 20; i++) items.add(item("低可信" + i, 3, "低" + i));
        items.add(item("官方公告", 10, "重要内容"));
        items.add(item("主流媒体", 8, "次重要"));

        var kept = AnalystBase.budget(items);
        assertTrue(kept.stream().anyMatch(i -> i.credibility() == 10),
            "最高可信度必须被保留");
        assertTrue(kept.stream().anyMatch(i -> i.credibility() == 8));
        assertEquals(10, kept.get(0).credibility(), "排序后第一条应是最高可信度");
    }

    /** 单条 content 截断，并留省略号提示"还有后续"。 */
    @Test
    void truncatesLongContentWithMarker() {
        var longText = "甲".repeat(2000);
        String out = AnalystBase.formatItem(item("公告", 9, longText));
        assertTrue(out.length() < 2000, "必须截断");
        assertTrue(out.contains("…"), "要留省略号，否则读的人以为原文就这么短");
        assertTrue(out.contains("cred:9/10"), "元信息不能被截掉");
    }

    /** 短内容原样保留（不要给正常数据加噪音）。 */
    @Test
    void shortContentUntouched() {
        String out = AnalystBase.formatItem(item("公告", 9, "短消息"));
        assertTrue(out.endsWith("短消息"));
        assertFalse(out.contains("…"));
    }

    @Test
    void emptyIsSafe() {
        assertEquals(List.of(), AnalystBase.budget(null));
        assertEquals(List.of(), AnalystBase.budget(List.of()));
        assertEquals("", AnalystBase.formatItem(null));
    }
}
