package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 终端 Markdown 渲染 —— 断言的判据是**去掉 ANSI 之后的文本**。
 *
 * <p>这类测试容易被"看着像"骗过去：样式对不对眼睛说了算，但**版式对不对**必须由宽度算出来。
 * 所以每个用例都先 strip 掉转义序列再比。
 */
class MarkdownRendererTest {

    private static List<String> render(String md, int width, boolean ansi) {
        var r = new MarkdownRenderer(width, ansi);
        var out = new ArrayList<>(r.feed(md));
        out.addAll(r.flush());
        return out;
    }

    /** 某个片段起始处的**显示列号**（中文占 2 列）。 */
    private static int colAt(String line, String needle) {
        int idx = line.indexOf(needle);
        assertTrue(idx >= 0, "找不到 " + needle + " 于 [" + line + "]");
        return MarkdownRenderer.displayWidth(line.substring(0, idx));
    }

    private static String strip(String s) {
        return s.replaceAll("\u001b\\[[0-9;]*m", "");
    }

    private static List<String> plain(String md, int width) {
        return render(md, width, false).stream().map(MarkdownRendererTest::strip).toList();
    }

    @Test
    void headingsLoseTheirHashes() {
        var out = plain("## 行情概览\n正文\n", 80);
        assertEquals("行情概览", out.get(0));
        assertEquals("正文", out.get(1));
    }

    @Test
    void bulletsBecomeDots() {
        var out = plain("- 现价 1444.99\n- 涨跌 -0.55%\n", 80);
        assertEquals("• 现价 1444.99", out.get(0));
        assertEquals("• 涨跌 -0.55%", out.get(1));
    }

    /** 有序列表保留编号（丢掉编号读者会以为顺序不重要）。 */
    @Test
    void orderedListsKeepNumbers() {
        var out = plain("1. 第一条\n2. 第二条\n", 80);
        assertEquals("1. 第一条", out.get(0));
        assertEquals("2. 第二条", out.get(1));
    }

    /**
     * 列表项换行时**续行只缩进，不重复编号/圆点**。
     *
     * <p>真机抓到的缺陷：一条长要点折成三行，每行都顶着 "1. "，
     * 读起来像三个并列的条目 —— 意思完全变了。
     */
    @Test
    void wrappedListItemKeepsOneMarker() {
        var out = plain("1. 三季报收入利润双增长，归母净利润六百四十四点七亿元，同比小幅增长。\n", 24);

        assertTrue(out.size() > 1, "应折行: " + out);
        assertTrue(out.get(0).startsWith("1. "), out.toString());
        for (int i = 1; i < out.size(); i++) {
            assertFalse(out.get(i).startsWith("1."), "续行不该重复编号: " + out);
            assertTrue(out.get(i).startsWith("   "), "续行该缩进对齐: " + out);
        }
    }

    /**
     * 列表项整行（含前缀）不超过终端宽度。
     *
     * <p>真机抓到的缺陷：折行时没扣前缀宽度，整行超出 3 列 → 终端自己硬折，
     * 把"资金"劈成"资"+"金"，读起来像错字。
     */
    @Test
    void wrappedListItemFitsIncludingPrefix() {
        var out = plain("3. 近期波动加剧，主力资金净流出四点八三亿元，且发生大宗交易，短线分歧明显。\n", 24);
        for (var l : out) {
            assertTrue(MarkdownRenderer.displayWidth(l) <= 24, "整行超宽: [" + l + "]");
        }
    }

    /** 代码块保留缩进，且里面的 `**` 不被当成加粗。 */
    @Test
    void codeFenceKeepsIndentAndLiteralMarkers() {
        var out = plain("```\n**不是加粗**\n  indented\n```\n", 80);
        assertTrue(out.stream().anyMatch(l -> l.contains("**不是加粗**")),
            "代码块里的标记要原样保留: " + out);
        assertTrue(out.stream().anyMatch(l -> l.contains("    indented")), out.toString());
    }

    /** 落单的 `**` 不能出现在输出里（流式切在中间时最典型）。 */
    @Test
    void danglingMarkersAreDropped() {
        var out = plain("毛利 **91.3\n", 80);
        assertFalse(out.toString().contains("**"), "不该漏出标记: " + out);
        assertTrue(out.get(0).contains("91.3"));
    }

    /** 粗体在纯文本模式下只去掉标记，字符一个不少。 */
    @Test
    void boldKeepsTextInPlainMode() {
        assertEquals("现价 1444.99 元", plain("现价 **1444.99** 元\n", 80).get(0));
    }

    @Test
    void boldEmitsAnsiWhenEnabled() {
        var styled = render("现价 **1444.99** 元\n", 80, true).get(0);
        assertTrue(styled.contains("\u001b[1m"), "应有加粗序列: " + styled);
        assertEquals("现价 1444.99 元", strip(styled));
    }

    // ── 表格：中文宽度是这里的全部难点 ──────────────────────

    /**
     * 表格按**显示宽度**对齐 —— 中文占两格。
     *
     * <p>用 {@code String.length()} 算宽度的实现，这一条必红：`茅台` 是 2 个字符 4 列宽。
     */
    @Test
    void tableAlignsByDisplayWidthNotCharCount() {
        var out = plain("""
            | 标的 | 价格 | 涨跌 |
            |---|---|---|
            | 茅台 | 1444.99 | -0.55% |
            | 贵州茅台 | 5 | +1% |
            """, 60);

        // 必须比**显示宽度**而不是 char index：`茅台` 是 2 个字符但占 4 列，
        // 用 indexOf 比较会在中文行之间产生假失败（第一版这么写就红了）
        var header = out.get(0);
        var row1 = out.get(2);
        var row2 = out.get(3);
        assertEquals(colAt(header, "价格"), colAt(row1, "1444.99"), "第二列应对齐: " + out);
        assertEquals(colAt(header, "价格"), colAt(row2, "5"), "第二列应对齐: " + out);
        assertEquals(colAt(header, "涨跌"), colAt(row1, "-0.55%"), "第三列应对齐: " + out);
        assertEquals(colAt(header, "涨跌"), colAt(row2, "+1%"), "第三列应对齐: " + out);
    }

    /** 表头下面有分隔线（纯文本也要，否则和正文糊在一起）。 */
    @Test
    void tableHasHeaderUnderline() {
        var out = plain("| a | b |\n|---|---|\n| 1 | 2 |\n", 60);
        assertTrue(out.get(1).matches("─+"), "表头下应有分隔线: " + out);
    }

    /** 超宽表格要缩到屏宽以内，不能顶着终端硬撑。 */
    @Test
    void wideTableFitsTheScreen() {
        var out = plain("""
            | 一个很长很长的列名 | 另一个很长很长的列名 |
            |---|---|
            | 一段很长很长很长很长很长很长的内容 | 另一段很长很长很长很长的内容 |
            """, 40);
        for (var l : out) {
            assertTrue(MarkdownRenderer.displayWidth(l) <= 40, "超宽: [" + l + "] = "
                + MarkdownRenderer.displayWidth(l));
        }
    }

    // ── 折行 ────────────────────────────────────────────────

    /** 中文没有空格，长句要能在任意处断开（按宽度，不是按词）。 */
    @Test
    void longChineseLineWrapsByWidth() {
        var out = plain("茅台现价一千四百四十四元九角九分，今日下跌百分之零点五五，成交额三十五亿。\n", 20);
        assertTrue(out.size() > 1, "应折成多行: " + out);
        for (var l : out) {
            assertTrue(MarkdownRenderer.displayWidth(l) <= 20, "超宽: [" + l + "]");
        }
    }

    /** 流式切分不影响结果：分几次喂，输出与一次喂一样。 */
    @Test
    void streamingChunksProduceTheSameOutput() {
        var md = "## 标题\n- 第一项 **加粗**\n| a | b |\n|---|---|\n| 1 | 2 |\n";
        var one = render(md, 60, false);

        var r = new MarkdownRenderer(60, false);
        var chunked = new ArrayList<String>();
        for (int i = 0; i < md.length(); i += 3) {
            chunked.addAll(r.feed(md.substring(i, Math.min(md.length(), i + 3))));
        }
        chunked.addAll(r.flush());

        assertEquals(one.stream().map(MarkdownRendererTest::strip).toList(), chunked);
    }

    /** 没写完的围栏也要收口 —— 否则后面所有正文都会被当成代码（暗色）。 */
    @Test
    void unclosedFenceDoesNotSwallowFollowingText() {
        var r = new MarkdownRenderer(80, true);
        r.feed("```\ncode\n");
        r.flush();
        var after = r.feed("正文 **加粗**\n");
        assertTrue(after.stream().anyMatch(l -> l.contains("\u001b[1m")),
            "flush 之后应退出代码块: " + after);
    }
}
