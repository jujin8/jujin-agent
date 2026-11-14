package com.jujin.agent.runtime.event;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.core.AgentContentBlock;
import com.jujin.agent.runtime.core.ModelStopReason;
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
        assertEquals("贵州茅台估值", p.toReply().text());
        assertFalse(p.toReply().hasToolCalls());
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

        var turn = p.toReply();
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

        var turn = p.toReply();
        assertEquals("我先查一下", turn.text());
        assertTrue(turn.hasToolCalls());
        assertEquals("get_quote", turn.toolCalls().get(0).name());
    }

    @Test
    void finishReasonDoesNotDropFinalUsageFrame() {
        var p = new LlmStreamParser();
        p.acceptLine(LlmStreamParser.frameOf("答"));
        assertFalse(p.acceptLine("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}"),
            "finish_reason 不是传输终止，后面还有 usage 帧");

        assertFalse(p.done());
        assertEquals("stop", p.finishReason());
        assertFalse(p.acceptLine("data: {\"choices\":[],\"usage\":{\"prompt_tokens\":11,"
            + "\"completion_tokens\":7,\"cache_read_input_tokens\":4}}"));
        assertFalse(p.done(), "usage 帧之后可能仍有 [DONE]");
        assertTrue(p.acceptLine(DONE));
        var reply = p.toReply();
        assertEquals(11, reply.usage().inputTokens());
        assertEquals(7, reply.usage().outputTokens());
        assertEquals(4, reply.usage().cacheReadTokens());
    }

    @Test
    void streamStopAndLengthWithToolCallsUseSharedMapping() {
        for (var sample : java.util.Map.of(
                "stop", ModelStopReason.TOOL_USE,
                "length", ModelStopReason.MAX_TOKENS).entrySet()) {
            var p = new LlmStreamParser();
            p.acceptLine("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{"
                + "\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"lookup\",\"arguments\":\"{}\"}}]}}]}");
            p.acceptLine("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\""
                + sample.getKey() + "\"}]}");
            var reply = p.toReply();
            assertEquals(1, reply.toolCalls().size());
            assertEquals(sample.getValue(), reply.modelStopReason(),
                "finish_reason=" + sample.getKey() + " 的映射必须与非流式一致");
        }
    }

    @Test
    void thinkingDeltasBecomeThinkingBlock() {
        var p = new LlmStreamParser();
        p.acceptLine("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"先分析\"}}]}");
        p.acceptLine("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"再判断\"}}]}");
        p.acceptLine(LlmStreamParser.frameOf("结论"));
        var reply = p.toReply();

        assertEquals("结论", reply.text());
        assertTrue(reply.blocks().stream().anyMatch(b -> b instanceof AgentContentBlock.Thinking));
        var thinking = reply.blocks().stream()
            .filter(b -> b instanceof AgentContentBlock.Thinking)
            .map(b -> ((AgentContentBlock.Thinking) b).thinking())
            .findFirst().orElse("");
        assertEquals("先分析再判断", thinking);
    }

    @Test
    void finishReasonMapsToModelStopReason() {
        var p = new LlmStreamParser();
        p.acceptLine("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"length\"}]}");
        assertEquals(ModelStopReason.MAX_TOKENS, p.toReply().modelStopReason());

        var q = new LlmStreamParser();
        q.acceptLine("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}");
        assertEquals(ModelStopReason.TOOL_USE, q.toReply().modelStopReason());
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
        assertEquals("", p.toReply().text());
    }

    /** 参数 JSON 坏了：保留调用与 name，args 为空，和非流式映射一致。 */
    @Test
    void malformedToolCallArguments_keepCallWithEmptyArgs() {
        var p = new LlmStreamParser();
        p.acceptLine("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{"
            + "\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"lookup\","
            + "\"arguments\":\"{bad\"}}]}}]}");
        p.acceptLine(DONE);

        var reply = p.toReply();
        assertEquals(1, reply.toolCalls().size());
        assertEquals("lookup", reply.toolCalls().get(0).name());
        assertTrue(reply.toolCalls().get(0).args().isEmpty());
    }

    /** 无名调用无法执行：丢弃该调用，但其它调用保留（与非流式一致）。 */
    @Test
    void namelessToolCall_isSkipped() {
        var p = new LlmStreamParser();
        p.acceptLine("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{"
            + "\"index\":0,\"id\":\"bad\"},{\"index\":1,\"id\":\"ok\","
            + "\"function\":{\"name\":\"a\",\"arguments\":\"{}\"}}]}}]}");
        p.acceptLine(DONE);

        var reply = p.toReply();
        assertEquals(1, reply.toolCalls().size());
        assertEquals("a", reply.toolCalls().get(0).name());
    }

    /** tool_calls 不是数组/元素不是对象：记协议错误，不能被当成网络断流重试。 */
    @Test
    void malformedToolCallsShapeIsMarked() {
        var p = new LlmStreamParser();
        p.acceptLine("data: {\"choices\":[{\"delta\":{\"tool_calls\":{}}}]}");
        p.acceptLine(DONE);

        assertTrue(p.malformedResponse());
        assertTrue(p.toReply().toolCalls().isEmpty());
    }

    @Test
    void citationsAreAttachedToTextBlockAndDeduplicated() {
        var p = new LlmStreamParser();
        p.acceptLine(LlmStreamParser.frameOf("结论"));
        p.acceptLine("data: {\"choices\":[{\"delta\":{\"annotations\":[{"
            + "\"type\":\"url_citation\",\"url_citation\":{\"url\":\"https://a.example\","
            + "\"title\":\"来源\"}}]}}]}");
        p.acceptLine("data: {\"choices\":[{\"delta\":{\"citations\":["
            + "\"https://a.example\"]}}]}");
        p.acceptLine(DONE);

        var reply = p.toReply();
        assertEquals(1, reply.citations().size());
        assertEquals("https://a.example", reply.citations().get(0).url());
        assertEquals("来源", reply.citations().get(0).title());
        assertEquals(1, reply.blocks().stream()
            .filter(b -> b instanceof AgentContentBlock.Text)
            .count());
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

        var turn = p.toReply();
        assertEquals(2, turn.toolCalls().size());
        assertEquals("t1", turn.toolCalls().get(0).name());
        assertEquals(1, ((Number) turn.toolCalls().get(0).args().get("x")).intValue());
        assertEquals("t2", turn.toolCalls().get(1).name());
        assertEquals(2, ((Number) turn.toolCalls().get(1).args().get("y")).intValue());
    }
}
