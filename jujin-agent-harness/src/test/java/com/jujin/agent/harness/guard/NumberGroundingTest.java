package com.jujin.agent.harness.guard;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 数字接地：**回答里的数字必须有出处**。
 *
 * <p>这几条断言防的是同一类事故 —— 工具没取到数，模型顺着往下写，
 * 而界面上它与正确回答长得一模一样。
 */
class NumberGroundingTest {

    private static final List<String> EVIDENCE = List.of(
        "600519 贵州茅台 | 最新价 1444.99 | 涨跌幅 0.55% | 成交额 3.2 亿元 | PE-TTM 28.4");

    @Test
    void groundedNumbersPass() {
        var r = NumberGrounding.check(
            "600519 最新价 1444.99 元，涨 0.55%，PE-TTM 28.4。", EVIDENCE, "茅台现在多少");
        assertTrue(r.clean(), "全部有出处，不该报：" + r.ungrounded());
        assertFalse(r.skipped());
    }

    @Test
    void fabricatedPriceIsCaught() {
        var r = NumberGrounding.check(
            "600519 最新价 1588.00 元，PE 32.5。", EVIDENCE, "茅台现在多少");
        assertFalse(r.clean());
        assertTrue(r.ungrounded().contains("1588.00"), r.ungrounded().toString());
        assertTrue(r.worthTelling(), "价格类数字一个就值得提示");
    }

    /** 用户自己给的数字当然算有出处（"我这 20 万怎么配"）。 */
    @Test
    void userSuppliedNumbersCount() {
        var r = NumberGrounding.check("按你的 20 万本金，单票上限 4 万。",
            EVIDENCE, "我有 20 万，单票上限 4 万");
        assertTrue(r.clean(), r.ungrounded().toString());
    }

    /** 没调工具 = 没有"出处"这个概念，直接跳过，避免把纯对话判成造假。 */
    @Test
    void skipsWhenNoToolEvidence() {
        var r = NumberGrounding.check("复利 10 年 8% 年化大约 2.16 倍。", List.of(), "讲讲复利");
        assertTrue(r.skipped());
        assertTrue(r.clean());
        assertFalse(r.worthTelling());
    }

    /** 年份不是数据点。 */
    @Test
    void yearsAreIgnored() {
        var r = NumberGrounding.check("2026 年的行情比 2024 年更集中。", EVIDENCE, "聊聊今年");
        assertTrue(r.clean(), r.ungrounded().toString());
    }

    /** 千分位差异不算新数字（否则正确回答会被判可疑）。 */
    @Test
    void thousandsSeparatorIsNormalized() {
        var r = NumberGrounding.check("成交额 3.2 亿元（约 32,000 万元）",
            List.of("成交额 3.2 亿元 / 32000 万元"), "成交额多少");
        assertTrue(r.clean(), r.ungrounded().toString());
    }

    /** 单个百分比多半是推算，不打扰；两个以上才提示。 */
    @Test
    void singlePercentIsNotWorthTelling() {
        var one = NumberGrounding.check("这只票占你组合的 37.5%。", EVIDENCE, "占比多少");
        assertFalse(one.clean());
        assertFalse(one.worthTelling(), "单个百分比可能只是推算，不该加脚注");

        var two = NumberGrounding.check("占 37.5%，另外 12.25% 在白酒。", EVIDENCE, "占比多少");
        assertTrue(two.worthTelling());
    }

    @Test
    void annotateAddsAQuoteBlockNotAConclusion() {
        var r = NumberGrounding.check("目标价 1888.00 元。", EVIDENCE, "目标价多少");
        String annotated = NumberGrounding.annotate("目标价 1888.00 元。", r);

        assertTrue(annotated.startsWith("目标价 1888.00 元。"));
        assertTrue(annotated.contains("> （系统校验）"), "要标明这是校验结果，不是模型自己说的：" + annotated);
        assertTrue(annotated.contains("1888.00"));
        assertTrue(annotated.contains("核对"));
    }

    @Test
    void annotateIsNoOpWhenClean() {
        String answer = "最新价 1444.99 元。";
        assertEquals(answer, NumberGrounding.annotate(answer,
            NumberGrounding.check(answer, EVIDENCE, "")));
        assertEquals("", NumberGrounding.note(null));
    }

    /**
     * 日期是口径，不是行情数据 —— 提示词要求每条事实带"截至 YYYY-MM-DD"，
     * 而工具结果里不会出现今天。实测不排除它，正确回答也会被挂"数字无出处"。
     */
    @Test
    void datesAreNotTreatedAsData() {
        var r = NumberGrounding.check(
            "最新价 1444.99 元，涨 0.55%（截至 2026-11-11）。", EVIDENCE, "茅台现在多少");
        assertTrue(r.clean(), "日期不是数据点：" + r.ungrounded());
        assertFalse(r.worthTelling());
        assertTrue(NumberGrounding.isDate("2026-11-11"));
        assertFalse(NumberGrounding.isDate("2026"));
        assertFalse(NumberGrounding.isDate("600519"));
    }

    /** 空白/空答案不该炸，也不该报。 */
    @Test
    void degenerateInputs() {
        assertTrue(NumberGrounding.check(null, EVIDENCE, null).clean());
        assertTrue(NumberGrounding.check("", EVIDENCE, "").clean());
        assertTrue(NumberGrounding.check("没有数字的一段话", EVIDENCE, "").clean());
        assertNull(NumberGrounding.annotate(null,
            new NumberGrounding.Result(List.of("1.23"), 1, false)));
    }

    /** 数量多的可疑项要截断显示，不能把一整张表倒给用户。 */
    @Test
    void noteTruncatesLongLists() {
        var many = new NumberGrounding.Result(
            List.of("1.11", "2.22", "3.33", "4.44", "5.55", "6.66", "7.77", "8.88"), 8, false);
        String note = NumberGrounding.note(many);
        assertTrue(note.contains("等 8 个"), note);
    }

    @Test
    void yearAndTrivialHelpers() {
        assertTrue(NumberGrounding.isYear("2026"));
        assertTrue(NumberGrounding.isYear("1999"));
        assertFalse(NumberGrounding.isYear("600519"));
        assertTrue(NumberGrounding.isTrivial("100%"));
        assertTrue(NumberGrounding.isTrivial("0.00"));
        assertFalse(NumberGrounding.isTrivial("1444.99"));
        assertEquals(1444.99, NumberGrounding.value("1,444.99"), 0.0001);
    }
}
