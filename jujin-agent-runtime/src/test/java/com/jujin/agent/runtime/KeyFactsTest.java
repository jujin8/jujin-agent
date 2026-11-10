package com.jujin.agent.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.context.KeyFacts;

/**
 * 事实抽取 —— 压缩"丢东西"之前要抄下来的那几个字。
 *
 * <p>只认形状，不理解语义。宁可多留（上限拦着），也别漏：漏一个数字，后面每一轮都在用它。
 */
class KeyFactsTest {

    @Test
    void picksCodesPricesPercentDates() {
        var text = "2026-10-30 收盘 1444.99 元，跌 0.55%，标的 600519，营收 1332 亿元";
        var facts = KeyFacts.extract(text, 12);

        assertTrue(facts.contains("2026-10-30"), facts);
        assertTrue(facts.contains("600519"), facts);
        assertTrue(facts.contains("1444.99"), facts);
        assertTrue(facts.contains("0.55%"), facts);
        assertTrue(facts.contains("1332"), facts);
    }

    /** 整数百分比也要认 —— "仓位 30%" 是最典型的持仓事实，第一版漏了它。 */
    @Test
    void picksIntPercentWithoutDecimals() {
        assertTrue(KeyFacts.extract("仓位 30%，成本 1444.99 元", 12).contains("30%"));
    }

    @Test
    void dedupesAndKeepsOrder() {
        var facts = KeyFacts.extract("600519 600519 1444.99 600519", 12);
        assertEquals("600519、1444.99", facts);
    }

    @Test
    void respectsTheCap() {
        var sb = new StringBuilder();
        for (int i = 0; i < 50; i++) sb.append(600000 + i).append(' ');
        var facts = KeyFacts.extract(sb.toString(), 5);
        assertEquals(5, facts.split("、").length, facts);
    }

    @Test
    void emptyWhenNoFacts() {
        assertEquals("", KeyFacts.extract("没有任何数字的一段话", 12));
        assertEquals("", KeyFacts.extract(null, 12));
        assertFalse(KeyFacts.any("纯文字"));
        assertTrue(KeyFacts.any("含 600519"));
    }

    /** 生成的那一行要自描述（读的人知道这是压缩过的）。 */
    @Test
    void lineIsSelfDescribing() {
        var line = KeyFacts.line("已压缩第 3 条起", "600519 现价 1444.99");
        assertNotNull(line);
        assertTrue(line.contains("已压缩"));
        assertTrue(line.contains("600519"));
        assertNull(KeyFacts.line("已压缩", "没有数字"), "没有要点就不该产生这行");
    }
}
