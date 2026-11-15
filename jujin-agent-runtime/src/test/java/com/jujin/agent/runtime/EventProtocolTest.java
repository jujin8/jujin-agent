package com.jujin.agent.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.StopReason;
import com.jujin.agent.runtime.core.ToolStatus;

/** 事件协议 v1 —— 版本、序号、类型稳定性，以及"内部类改了协议不变"。 */
class EventProtocolTest {

    /** 从 AgentLoop 的真实事件流生成信封，覆盖全部类型。 */
    private static List<EventProtocol.Envelope> envelopesOf(AgentLoop.Outcome outcome,
                                                            List<AgentEvent> events) {
        var f = new EventProtocol.EnvelopeFactory(() -> 1234567890L);
        var out = new ArrayList<EventProtocol.Envelope>();
        for (var e : events) out.add(f.wrap(e));
        return out;
    }

    @Test
    void envelopeCarriesVersionSeqAndType() {
        var reg = new ToolRegistry().register(new Tool() {
            @Override public String name() { return "t"; }
            @Override public String description() { return "t"; }
            @Override public Map<String, Object> parametersSchema() { return Map.of("type", "object"); }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) { return "r"; }
        });
        var model = new AgentModel() {
            private int n = 0;
            @Override public AgentReply next(List<AgentMessage> h, List<ToolSpec> s) {
                return n++ == 0 ? AgentReply.calls(AgentReply.call("c1", "t", Map.of()))
                    : AgentReply.finalText("完成");
            }
        };
        var events = new ArrayList<AgentEvent>();
        var outcome = new AgentLoop(5, 4, events::add).run(model, reg, "你好");

        var envelopes = envelopesOf(outcome, events);
        assertFalse(envelopes.isEmpty());
        for (int i = 0; i < envelopes.size(); i++) {
            var e = envelopes.get(i);
            assertEquals(EventProtocol.VERSION, e.v(), "每封信封都带版本");
            assertEquals(i + 1, e.seq(), "序号从 1 起单调递增");
            assertEquals(1234567890L, e.at(), "时钟可注入");
            assertNotNull(e.type());
        }
        // 首尾类型固定为 turn_started / finished
        assertEquals("turn_started", envelopes.get(0).type());
        assertEquals("finished", envelopes.get(envelopes.size() - 1).type());
    }

    @Test
    void modelRespondedCarriesCitationsInPayload() {
        var e = new AgentEvent.ModelResponded(1, 0, true,
            List.of(new com.jujin.agent.runtime.core.AgentCitation(
                "https://a.example", "来源", "")));
        var data = EventProtocol.dataOf(e);
        assertTrue(data.containsKey("citations"));
        var list = (List<?>) data.get("citations");
        assertEquals(1, list.size());
        assertEquals("https://a.example",
            ((Map<?, ?>) list.get(0)).get("url"));
    }

    @Test
    void allEventTypesMapToStableNames() {
        assertEquals("turn_started", EventProtocol.typeOf(new AgentEvent.TurnStarted(1)));
        assertEquals("model_responded", EventProtocol.typeOf(new AgentEvent.ModelResponded(1, 2, true, List.of())));
        assertEquals("tool_started", EventProtocol.typeOf(new AgentEvent.ToolStarted(1, "c", "t")));
        assertEquals("tool_finished", EventProtocol.typeOf(
            new AgentEvent.ToolFinished(1, "c", "t", true, 5, null, ToolStatus.OK, 0, 0)));
        assertEquals("finished", EventProtocol.typeOf(
            new AgentEvent.Finished(StopReason.MODEL_DONE, 1, 1, 0)));
    }

    @Test
    void finishedEnvelopeCarriesOutcomeCounts() {
        var f = new EventProtocol.EnvelopeFactory();
        var env = f.wrap(new AgentEvent.Finished(StopReason.MAX_TURNS, 12, 9, 2));
        assertEquals("MAX_TURNS", env.data().get("reason"));
        assertEquals(12, env.data().get("turns"));
        assertEquals(9, env.data().get("toolCalls"));
        assertEquals(2, env.data().get("toolFailures"));
    }

    @Test
    void toolFinishedCarriesStructuredStatus() {
        var f = new EventProtocol.EnvelopeFactory();
        var env = f.wrap(new AgentEvent.ToolFinished(1, "c", "refresh", true, 5, null,
            ToolStatus.PARTIAL, 2, 1));
        assertEquals("PARTIAL", env.data().get("status"));
        assertEquals(2, env.data().get("succeeded"));
        assertEquals(1, env.data().get("failed"));
    }

    @Test
    void toolFinishedOmitsErrorWhenOk() {
        var f = new EventProtocol.EnvelopeFactory();
        var ok = f.wrap(new AgentEvent.ToolFinished(1, "c", "t", true, 5, null, ToolStatus.OK, 0, 0));
        assertFalse(ok.data().containsKey("error"), "成功时不带 error 字段");

        var bad = f.wrap(new AgentEvent.ToolFinished(1, "c", "t", false, 5, "上游 503",
            ToolStatus.FAILED, 0, 0));
        assertEquals("上游 503", bad.data().get("error"));
    }

    @Test
    void toMapIsJsonFriendly() {
        var f = new EventProtocol.EnvelopeFactory();
        var m = f.wrap(new AgentEvent.TurnStarted(3)).toMap();
        assertEquals(List.of("v", "seq", "type", "at", "data"), new ArrayList<>(m.keySet()),
            "键顺序稳定（日志/diff 友好）");
        assertInstanceOf(Integer.class, m.get("v"));
        assertInstanceOf(Long.class, m.get("seq"));
    }

    /** 并行工具会从多个线程发事件 —— seq 必须无重复、无丢失。 */
    @Test
    void seqIsSafeUnderConcurrency() throws Exception {
        var f = new EventProtocol.EnvelopeFactory();
        int threads = 8, per = 50;
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var seqs = java.util.Collections.synchronizedSet(new java.util.HashSet<Long>());
        var futures = new ArrayList<java.util.concurrent.Future<?>>();
        for (int t = 0; t < threads; t++) {
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < per; i++) seqs.add(f.wrap(new AgentEvent.TurnStarted(1)).seq());
                return null;
            }));
        }
        start.countDown();
        for (var fu : futures) fu.get();
        pool.shutdownNow();

        assertEquals(threads * per, seqs.size(), "序号必须唯一");
        assertEquals(threads * per, f.lastSeq());
    }
}
