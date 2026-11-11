package com.jujin.agent.assess.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 半截 JSON 的字段预览 —— 关键是**任意位置切开**都不能出错。
 *
 * <p>流式输入的边界完全由网关决定：键名可能被切成 `"llm_the` / `sis"`，转义可能停在 `\`，
 * unicode 转义可能只到了两位。这些都得能"停住等下一段"，而不是猜或丢。
 */
class StreamFieldPreviewTest {

    private static final String JSON =
        "{\"llm_summary\":\"概览\",\"llm_thesis\":\"政策面回暖，估值仍有修复空间。\",\"position\":0}";

    /** 一次性喂完整 JSON：只取到目标字段的值，别的字段不掺进来。 */
    @Test
    void extractsOnlyTheRequestedField() {
        var p = new StreamFieldPreview("llm_thesis");
        var out = new ArrayList<String>();
        p.feed(JSON, out::add);

        assertEquals(List.of("政策面回暖，估值仍有修复空间。"), out);
        assertEquals("政策面回暖，估值仍有修复空间。", p.text());
        assertTrue(p.finished());
    }

    /** **逐字节**喂（最苛刻的切分）：结果必须与一次性喂完全一致。 */
    @Test
    void survivesEveryPossibleSplit() {
        var p = new StreamFieldPreview("llm_thesis");
        var sb = new StringBuilder();
        for (char c : JSON.toCharArray()) p.feed(String.valueOf(c), sb::append);

        assertEquals("政策面回暖，估值仍有修复空间。", sb.toString());
        assertTrue(p.finished());
    }

    /** 转义：引号、换行、反斜杠 —— 增量边界落在转义中间也不能吐出乱码。 */
    @Test
    void decodesEscapesAcrossChunkBoundaries() {
        String json = "{\"llm_thesis\":\"他说\\\"买入\\\"，然后\\n离场\\\\\"}";
        var p = new StreamFieldPreview("llm_thesis");
        var sb = new StringBuilder();
        for (char c : json.toCharArray()) p.feed(String.valueOf(c), sb::append);

        assertEquals("他说\"买入\"，然后\n离场\\", sb.toString());
    }

    /** unicode 转义被切开两半时也要正确还原。 */
    @Test
    void handlesUnicodeEscapesSplitAcrossChunks() {
        var p = new StreamFieldPreview("llm_thesis");
        var sb = new StringBuilder();
        // "茅台" 的 unicode 转义，故意在中间切开
        for (String chunk : List.of("{\"llm_thesis\":\"\\u", "8305", "\\u53f0", "\"}")) {
            p.feed(chunk, sb::append);
        }
        assertEquals("茅台", sb.toString());
    }

    /** 字段还没出现时什么都不推（不能把前面的字段当正文）。 */
    @Test
    void emitsNothingBeforeTheFieldStarts() {
        var p = new StreamFieldPreview("llm_thesis");
        var out = new ArrayList<String>();
        p.feed("{\"llm_summary\":\"概览\",\"llm_the", out::add);

        assertTrue(out.isEmpty());
        assertFalse(p.started());
    }

    /** 一直没有这个字段 → 全程不推；不能因此抛异常或卡住。 */
    @Test
    void missingFieldProducesNothing() {
        var p = new StreamFieldPreview("llm_thesis");
        var out = new ArrayList<String>();
        p.feed("{\"llm_summary\":\"概览\"}", out::add);

        assertTrue(out.isEmpty());
        assertEquals("", p.text());
        assertFalse(p.started());
    }

    /** 值与键必须精确匹配：`my_llm_thesis` 不能被当成 `llm_thesis`。 */
    @Test
    void doesNotMatchSubstringKeys() {
        var p = new StreamFieldPreview("llm_thesis");
        var out = new ArrayList<String>();
        p.feed("{\"my_llm_thesis\":\"错的\",\"llm_thesis\":\"对的\"}", out::add);

        assertEquals(List.of("对的"), out);
    }

    /** 增量回调给的是**新增部分**，不是累积快照。 */
    @Test
    void deltaIsIncrementalNotCumulative() {
        var p = new StreamFieldPreview("llm_thesis");
        var deltas = new ArrayList<String>();
        p.feed("{\"llm_thesis\":\"一二", deltas::add);
        p.feed("三四", deltas::add);

        assertEquals(List.of("一二", "三四"), deltas);
        assertEquals("一二三四", p.text());
    }
}
