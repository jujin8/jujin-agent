package com.jujin.agent.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.runtime.event.RunSink;
import com.jujin.agent.runtime.core.StopReason;

/**
 * 一轮的出口契约：**finished 恰好一次**。
 *
 * <p>两个方向都要钉住 —— 少了客户端永远等，多了客户端提前收摊丢掉后半段。
 * 而这两种坏法在服务端都**不报错**，所以只能靠类型 + 测试。
 */
class RunSinkTest {

    @Test
    void finishedIsForwardedExactlyOnce() {
        var seen = new ArrayList<AgentEvent>();
        var sink = RunSink.of(seen::add);

        assertTrue(sink.finish(StopReason.MODEL_DONE, 2, 1, 0));
        assertFalse(sink.finish(StopReason.MAX_TURNS, 9, 9, 9), "第二个 finished 必须被挡下");
        assertTrue(sink.closed());

        assertEquals(1, seen.size(), "下游只该收到一条 finished");
        assertEquals(StopReason.MODEL_DONE,
            ((AgentEvent.Finished) seen.get(0)).reason(), "认第一条，不是后到的");
    }

    /** 普通事件不设闸：一轮里可以有几十条 turn_started / tool_*。 */
    @Test
    void nonFinishedEventsPassThroughUnchanged() {
        var seen = new ArrayList<AgentEvent>();
        var sink = RunSink.of(seen::add);

        sink.emit(new AgentEvent.TurnStarted(1));
        sink.emit(new AgentEvent.TurnStarted(2));
        sink.emit(new AgentEvent.ToolStarted(2, "c1", "search"));
        sink.emit(new AgentEvent.Finished(StopReason.MODEL_DONE, 2, 1, 0));

        assertEquals(List.of("TurnStarted", "TurnStarted", "ToolStarted", "Finished"),
            seen.stream().map(e -> e.getClass().getSimpleName()).toList());
        assertTrue(sink.closed());
    }

    /** 兜底只补一次；已经正常收尾的轮次不再补。 */
    @Test
    void ensureClosedIsANoOpWhenAlreadyFinished() {
        var seen = new ArrayList<AgentEvent>();
        var sink = RunSink.of(seen::add);

        sink.finish(StopReason.MODEL_ERROR, 1, 0, 0);
        sink.ensureClosed(StopReason.ABORTED, 1, 0, 0);

        assertEquals(1, seen.size(), "补发不该在已收尾的轮上再发一条");
        assertEquals(StopReason.MODEL_ERROR, ((AgentEvent.Finished) seen.get(0)).reason());
    }

    @Test
    void ensureClosedFillsTheGapWhenNothingWasSent() {
        var seen = new ArrayList<AgentEvent>();
        var sink = RunSink.of(seen::add);

        sink.emit(new AgentEvent.TurnStarted(1));
        sink.ensureClosed(StopReason.ABORTED, 1, 2, 1);

        var finished = (AgentEvent.Finished) seen.get(seen.size() - 1);
        assertEquals(StopReason.ABORTED, finished.reason());
        assertEquals(1, finished.turns());
        assertEquals(2, finished.toolCalls(), "兜底也要说清跑过什么，不能报 0 糊过去");
        assertEquals(1, finished.toolFailures());
    }

    /** 观察者故障（写盘/广播挂了）不得反向杀掉一轮对话。 */
    @Test
    void downstreamFailureDoesNotEscape() {
        var sink = RunSink.of(e -> { throw new IllegalStateException("广播挂了"); });

        assertDoesNotThrow(() -> {
            sink.emit(new AgentEvent.TurnStarted(1));
            sink.finish(StopReason.MODEL_DONE, 1, 0, 0);
        });
        assertTrue(sink.closed(), "下游失败也要算收尾过，否则兜底会再发一次");
    }

    /** 同一个出口不会被两处并发收尾。 */
    @Test
    void concurrentFinishSendsOne() throws Exception {
        var count = new java.util.concurrent.atomic.AtomicInteger();
        var sink = RunSink.of(e -> count.incrementAndGet());
        var threads = new ArrayList<Thread>();
        for (int i = 0; i < 8; i++) {
            threads.add(Thread.ofVirtual().start(
                () -> sink.finish(StopReason.MODEL_DONE, 1, 0, 0)));
        }
        for (var t : threads) t.join();

        assertEquals(1, count.get());
    }
}
