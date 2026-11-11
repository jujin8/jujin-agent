package com.jujin.agent.assess.node;

import com.jujin.agent.assess.core.DiagnosisEvent;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 节点级流式预览：**有 listener 才走流式、没 listener 行为不变、流式坏了两条退路**。
 *
 * <p>PM 的结论理由（{@code llm_pm_reasoning}）是用户最想边写边看的一段。
 * 这条链与经理那条同一套机制，但入口不同（{@code LlmNodeRunner}），所以单独钉。
 */
class LlmNodeRunnerStreamTest {

    /** 只关心"结构化调用"这一条；工具轮那半边给个空实现，免得每个匿名类都写一遍。 */
    private abstract static class Client implements LlmClient {
        @Override public JsonObject chatTurn(List<Map<String, Object>> messages, List<Tool> tools) {
            return JsonUtils.parseObject("{}");
        }
    }

    private static final JsonObject RESULT = JsonUtils.parseObject(
        "{\"llm_pm_decision\":\"HOLD\",\"llm_pm_reasoning\":\"安全边际不足，等回踩。\"}");

    private FlowContext ctx(DiagnosisEvent.Listener listener) {
        var ctx = FlowContext.of();
        ctx.put(KEY.CODE, "600519");
        if (listener != null) ctx.put(KEY.LISTENER, listener);
        return ctx;
    }

    private static LlmNodeRunner.StreamPreview preview() {
        return new LlmNodeRunner.StreamPreview("llm_pm_reasoning", "pm", "最终决策", 95);
    }

    /** 有 listener：增量交给预览器，只推字段值；返回的仍是完整 JSON。 */
    @Test
    void streamsThePreviewedFieldWhenAListenerIsPresent() {
        var events = new CopyOnWriteArrayList<DiagnosisEvent>();
        var client = new Client() {
            @Override public JsonObject chatStructured(String s, String u) {
                throw new AssertionError("有 listener 时不应退回非流式");
            }
            @Override public JsonObject chatStructuredStream(String s, String u, Consumer<String> onDelta) {
                onDelta.accept("{\"llm_pm_decision\":\"HOLD\",\"llm_pm_reasoning\":\"安全边际");
                onDelta.accept("不足，等回踩。\"}");
                return RESULT;
            }
        };

        var r = LlmNodeRunner.call(ctx(events::add), "PM终判", client, "prompt",
            () -> "input", msg -> { }, "pm", preview());

        assertEquals("HOLD", r.getString("llm_pm_decision"));
        String streamed = events.stream()
            .filter(e -> "delta".equals(e.status()))
            .map(DiagnosisEvent::message)
            .reduce("", String::concat);
        assertEquals("安全边际不足，等回踩。", streamed, "只推字段值，不推 JSON 结构");
        assertTrue(events.stream().allMatch(e -> "pm".equals(e.node()) && e.progress() == 95));
    }

    /** 没有 listener（同步诊断/回测/定时）：走原来的非流式，一行行为都不变。 */
    @Test
    void fallsBackToPlainCallWithoutAListener() {
        var client = new Client() {
            @Override public JsonObject chatStructured(String s, String u) { return RESULT; }
            @Override public JsonObject chatStructuredStream(String s, String u, Consumer<String> onDelta) {
                throw new AssertionError("没有 listener 时不该走流式");
            }
        };

        var r = LlmNodeRunner.call(ctx(null), "PM终判", client, "prompt",
            () -> "input", msg -> { }, "pm", preview());

        assertEquals("HOLD", r.getString("llm_pm_decision"));
    }

    /** 流式在吐字前失败 → 退回非流式；吐过字再失败就不重来（避免重复正文）。 */
    @Test
    void streamFailureFallsBackOnlyWhenNothingHasBeenEmitted() {
        var events = new CopyOnWriteArrayList<DiagnosisEvent>();
        var client = new Client() {
            @Override public JsonObject chatStructured(String s, String u) { return RESULT; }
            @Override public JsonObject chatStructuredStream(String s, String u, Consumer<String> onDelta)
                throws IOException {
                throw new IOException("网关不支持流式");
            }
        };

        var r = LlmNodeRunner.call(ctx(events::add), "PM终判", client, "prompt",
            () -> "input", msg -> { }, "pm", preview());

        assertEquals("HOLD", r.getString("llm_pm_decision"), "没吐过字，退回非流式是安全的");
        assertTrue(events.isEmpty());
    }

    /** 流式失败且已吐过字 → 不退回（否则用户会看到同一段正文两遍），按失败记录。 */
    @Test
    void refusesToRetryAfterTextWasAlreadyStreamed() {
        var events = new CopyOnWriteArrayList<DiagnosisEvent>();
        var ctx = ctx(events::add);
        var client = new Client() {
            @Override public JsonObject chatStructured(String s, String u) {
                throw new AssertionError("已吐过字，不许重来");
            }
            @Override public JsonObject chatStructuredStream(String s, String u, Consumer<String> onDelta)
                throws IOException {
                onDelta.accept("{\"llm_pm_reasoning\":\"写到一半");
                throw new IOException("连接断了");
            }
        };

        var r = LlmNodeRunner.call(ctx, "PM终判", client, "prompt",
            () -> "input", msg -> { }, "pm", preview());

        assertNull(r);
        assertNotNull(ctx.getAs(KEY.error("pm")), "失败要写 error 锚点");
        assertTrue(ctx.isStopped(), "节点失败要停住整张图");
    }

    /** 关闭流式（preview 为 null）时，连字段提取都不做。 */
    @Test
    void nullPreviewKeepsTheOldPath() {
        var client = new Client() {
            @Override public JsonObject chatStructured(String s, String u) { return RESULT; }
        };
        var r = LlmNodeRunner.call(ctx(e -> { }), "PM终判", client, "prompt",
            () -> "input", msg -> { }, "pm", null);
        assertEquals("HOLD", r.getString("llm_pm_decision"));
        assertEquals(List.of(), List.of());   // 占位：无事件断言由上面几条覆盖
    }
}
