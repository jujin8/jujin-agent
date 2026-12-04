package com.jujin.agent.runtime;

import com.jujin.agent.runtime.context.ContextRebuild;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.event.EventProtocol;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 上下文恢复状态机与有界交接的纯逻辑测试。 */
class ContextRebuildTest {

    private static EventProtocol.Envelope event(long seq, ContextRebuild.Status s) {
        return new EventProtocol.Envelope(EventProtocol.VERSION, seq,
            "context_rebuild", 0, ContextRebuild.data(s));
    }

    @Test
    void stateMachineStopsAfterMaxAttempts() {
        var events = new ArrayList<EventProtocol.Envelope>();
        events.add(event(1, ContextRebuild.Status.required(9_000, 9_000)));
        var s = ContextRebuild.status(events);
        assertEquals(ContextRebuild.State.REQUIRED, s.state());
        assertTrue(s.needsRebuild());
        assertFalse(s.blocked());

        s = s.starting(4_000);
        events.add(event(2, s));
        assertEquals(1, s.attempt());
        assertEquals(ContextRebuild.State.REBUILDING, ContextRebuild.status(events).state());

        s = s.failed("overflow", 9_000, 9_000);
        events.add(event(3, s));
        assertEquals(1, ContextRebuild.status(events).failures());
        assertTrue(ContextRebuild.status(events).needsRebuild());

        s = s.starting(3_000);
        s = s.failed("overflow", 9_000, 9_000);
        events.add(event(4, s));
        s = s.starting(2_000);
        s = s.failed("overflow", 9_000, 9_000);
        events.add(event(5, s));

        var exhausted = ContextRebuild.status(events);
        assertEquals(3, exhausted.failures());
        assertTrue(exhausted.exhausted());
        assertTrue(exhausted.blocked());
        assertFalse(exhausted.needsRebuild(), "达到上限后不得无限重试");
    }

    @Test
    void completedResetsTheRecoveryState() {
        var events = new ArrayList<EventProtocol.Envelope>();
        var s = ContextRebuild.Status.required(20_000, 20_000).starting(4_000)
            .completed(20_000, 4_000);
        events.add(event(1, s));

        var read = ContextRebuild.status(events);
        assertEquals(ContextRebuild.State.COMPLETED, read.state());
        assertFalse(read.needsRebuild());
        assertFalse(read.blocked());
        assertEquals(0, read.failures());
    }

    @Test
    void boundedHandoffKeepsDigestRecentMessagesAndFactsButNoToolText() {
        var history = new ArrayList<AgentMessage>();
        history.add(AgentMessage.assistant("[此前对话摘要] 用户关注 300750"));
        history.add(AgentMessage.user("旧问题 " + "x".repeat(2_000)));
        history.add(AgentMessage.assistant("旧回答 " + "y".repeat(2_000)));
        history.add(AgentMessage.tool("c1", "quote", "SECRET_TOOL_RAW ".repeat(500)));
        history.add(AgentMessage.user("最近问题 300750 现价 188.88"));
        history.add(AgentMessage.assistant("最近回答"));

        var handoff = ContextRebuild.boundedHandoff(history);
        var text = handoff.stream().map(AgentMessage::text).toList().toString();

        assertTrue(handoff.get(0).text().startsWith("[此前对话摘要]"));
        assertTrue(handoff.get(0).text().contains("上下文已重建"));
        assertTrue(handoff.get(0).text().contains("300750"), "旧对话里的关键数字要留下: " + text);
        assertFalse(text.contains("SECRET_TOOL_RAW"), "旧工具原文不得重放");
        assertTrue(text.contains("最近问题"), "最近对话要保留");
        assertTrue(ContextRebuild.chars(handoff) <= ContextRebuild.HANDOFF_MAX_CHARS,
            "交接必须有界: " + ContextRebuild.chars(handoff));
        assertTrue(handoff.stream().noneMatch(m -> m.role() == AgentMessage.Role.TOOL));
    }

    @Test
    void boundedHandoffClipsOversizedRecentText() {
        var history = List.of(
            AgentMessage.user("Q"),
            AgentMessage.assistant("A".repeat(ContextRebuild.HANDOFF_MAX_CHARS * 2)));

        var handoff = ContextRebuild.boundedHandoff(history);

        assertTrue(ContextRebuild.chars(handoff) <= ContextRebuild.HANDOFF_MAX_CHARS);
        assertTrue(handoff.stream().anyMatch(m -> m.text().endsWith("…")),
            "超长最近消息要显式截断: " + handoff);
    }

    @Test
    void unknownEventFieldsDegradeToHealthy() {
        var events = List.of(new EventProtocol.Envelope(EventProtocol.VERSION, 1,
            "context_rebuild", 0, Map.of("state", "not-a-state")));
        assertEquals(ContextRebuild.State.HEALTHY, ContextRebuild.status(events).state());
    }
}
