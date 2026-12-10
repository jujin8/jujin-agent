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

    /** 百分比若等于两个工具值的差/比，算有源（止损距离、阈值距离）。 */
    @Test
    void derivedPercentFromToolValuesIsGrounded() {
        var r = NumberGrounding.check(
            "止损距离 2.5%，距失效线 1.69%。",
            List.of("现价 202.74 最低 197.66 毛利率 20.69% 失效线 19%"), "");
        assertTrue(r.clean(), r.ungrounded().toString());
    }

    /**
     * 整数写法是证据值的舍入，不算编造。
     *
     * <p>实测：工具给「营收 4421.37 亿元」，回答写「营收 4421 亿元」，
     * 旧逻辑按字面比对判成无出处 —— 典型的误报。
     */
    @Test
    void integerRoundedFromToolValueIsGrounded() {
        var r = NumberGrounding.check(
            "前三季营收 4421 亿元，净利 645 亿元。",
            List.of("营收Yi 4421.37 净利Yi 645.30 毛利率 22.72%"), "");
        assertTrue(r.clean(), r.ungrounded().toString());
    }

    /**
     * 长证据里的舍入值也要认。
     *
     * <p>实测：60 日 K 线 + 新闻正文会把「数值列表」的 240 项上限撑满，
     * 排在新闻末尾的「大宗交易 6618.07 万元」就比不到了，回答写「6618 万元」被误报。
     */
    @Test
    void integerRoundedFromTrailingEvidenceIsGrounded() {
        var noise = new StringBuilder();
        for (int i = 0; i < 300; i++) noise.append("2026-11-").append(i % 28 + 1)
            .append(" 收 ").append(200 + i % 50).append('.').append(i % 100)
            .append(" 成交额 ").append(1000 + i * 7).append(".25\n");
        noise.append("大宗交易成交金额6618.07万元，机构专用席位买入。");
        var r = NumberGrounding.check(
            "12-09 机构席位买入 6618 万元。", List.of(noise.toString()), "");
        assertTrue(r.clean(), r.ungrounded().toString());
    }

    /** 带小数的数字仍必须逐字对上，不能用舍入规则放行编造的精确值。 */
    @Test
    void fabricatedDecimalIsStillCaught() {
        var r = NumberGrounding.check(
            "营收 4421.63 亿元。", List.of("营收Yi 4421.37"), "");
        assertFalse(r.clean(), "带小数的偏差值不该被当成舍入");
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
