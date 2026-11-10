package com.jujin.agent.runtime.event;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.event.LlmStreamParser;

/**
 * 流式解析 —— 把"帧"拼回"语义"。
 *
 * <p>这层能离线测，是整个流式路径最值的一点：正文增量拼接、tool_calls 分片归并、
 * 结束判定、以及"坏帧不拖垮整条流"都在这里。真接上游时剩下的只是"读 socket → 喂行"。
 */
class LlmStreamParserTest {

    private static final String DONE = "data: [DONE]";

    @Test
    void contentDeltasAreConcatenated() {
        var p = new LlmStreamParser();
        p.acceptLine(LlmStreamParser.frameOf("贵州"));
        p.acceptLine(LlmStreamParser.frameOf("茅台"));
        p.acceptLine(LlmStreamParser.frameOf("估值"));
        p.acceptLine(DONE);

        assertTrue(p.done());
        assertEquals("贵州茅台估值", p.contentSoFar());
        assertEquals("贵州茅台估值", p.toTurn().text());
        assertFalse(p.toTurn().hasToolCalls());
    }

    /** tool_calls 分片：id/name 只在首帧，arguments 逐帧拼接 —— 必须归并成一个调用。 */
    @Test
    void toolCallFragmentsAreMerged() {
        var p = new LlmStreamParser();
        p.acceptLine("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{"
            + "\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"web_fetch\",\"arguments\":\"{\\\"url\\\":\\\"http\"}}]}}]}");
        p.acceptLine("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{"
            + "\"index\":0,\"function\":{\"arguments\":\"s://a.example/\\\"}\"}}]}}]}");
        p.acceptLine(DONE);

        var turn = p.toTurn();
        assertTrue(turn.hasToolCalls());
        assertEquals(1, turn.toolCalls().size());
        assertEquals("c1", turn.toolCalls().get(0).id());
        assertEquals("web_fetch", turn.toolCalls().get(0).name());
        assertEquals("https://a.example/", turn.toolCalls().get(0).args().get("url"));
    }

    /** 正文与工具调用可以同时出现（模型"边解释边调工具"）。 */
    @Test
    void contentAndToolCallsCoexist() {
        var p = new LlmStreamParser();
        p.acceptLine(LlmStreamParser.frameOf("我先查一下"));
        p.acceptLine("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{"
            + "\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"get_quote\",\"arguments\":\"{}\"}}]}}]}");

        var turn = p.toTurn();
        assertEquals("我先查一下", turn.text());
        assertTrue(turn.hasToolCalls());
        assertEquals("get_quote", turn.toolCalls().get(0).name());
    }

    @Test
    void finishReasonEndsStream() {
        var p = new LlmStreamParser();
        p.acceptLine(LlmStreamParser.frameOf("答"));
        assertTrue(p.acceptLine("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}"));

        assertTrue(p.done());
        assertEquals("stop", p.finishReason());
    }

    /** keep-alive 注释行与空行必须忽略（否则会被当坏帧计数）。 */
    @Test
    void keepAliveAndBlankLinesIgnored() {
        var p = new LlmStreamParser();
        p.acceptLine(": ping");
        p.acceptLine("");
        p.acceptLine("   ");
        p.acceptLine("event: message");
        p.acceptLine(LlmStreamParser.frameOf("内容"));

        assertEquals(0, p.badFrames(), "注释/空行不是坏帧");
        assertEquals(1, p.frames(), "只应计一帧");
        assertEquals("内容", p.contentSoFar());
    }

    /** 单帧 JSON 坏掉 → 跳过该帧，不拖垮整条流。 */
    @Test
    void badFrameIsSkipped() {
        var p = new LlmStreamParser();
        p.acceptLine(LlmStreamParser.frameOf("好"));
        p.acceptLine("data: {这不是 JSON");
        p.acceptLine(LlmStreamParser.frameOf("还好"));

        assertEquals(1, p.badFrames());
        assertEquals("好还好", p.contentSoFar(), "好帧必须继续累积");
    }

    /** 空响应（没有任何帧）→ 空文本，不误判为错误。 */
    @Test
    void emptyStreamYieldsEmptyText() {
        var p = new LlmStreamParser();
        p.acceptLine(DONE);
        assertTrue(p.done());
        assertEquals("", p.contentSoFar());
        assertEquals("", p.toTurn().text());
    }

    /** 并行多工具：两路分片交错，按 index 归并（复用累积器的语义）。 */
    @Test
    void parallelToolCallsInterleaved() {
        var p = new LlmStreamParser();
        p.acceptLine("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{"
            + "\"index\":0,\"id\":\"a\",\"function\":{\"name\":\"t1\",\"arguments\":\"{\\\"x\\\":\"}}]}}]}");
        p.acceptLine("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{"
            + "\"index\":1,\"id\":\"b\",\"function\":{\"name\":\"t2\",\"arguments\":\"{\\\"y\\\":\"}}]}}]}");
        p.acceptLine("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{"
            + "\"index\":0,\"function\":{\"arguments\":\"1}\"}}]}}]}");
        p.acceptLine("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{"
            + "\"index\":1,\"function\":{\"arguments\":\"2}\"}}]}}]}");

        var turn = p.toTurn();
        assertEquals(2, turn.toolCalls().size());
        assertEquals("t1", turn.toolCalls().get(0).name());
        assertEquals(1, ((Number) turn.toolCalls().get(0).args().get("x")).intValue());
        assertEquals("t2", turn.toolCalls().get(1).name());
        assertEquals(2, ((Number) turn.toolCalls().get(1).args().get("y")).intValue());
    }
}
