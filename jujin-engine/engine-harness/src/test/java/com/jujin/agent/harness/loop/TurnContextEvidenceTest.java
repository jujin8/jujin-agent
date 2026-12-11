package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.ledger.ToolLedger;
import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.SessionStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 本轮上下文从会话可见历史渲染跨轮证据卡片（而不仅靠内存账本）。 */
class TurnContextEvidenceTest {

    @Test
    void rendersEvidenceCardsFromVisibleHistory() {
        var store = new SessionStore(new InMemorySessionRepository());
        var recorder = new SessionRecorder(store, "local", "s1");
        recorder.progress("evidence", Map.of(
            "maxSeq", 2,
            "entries", List.of(
                Map.of("id", "E1", "title", "公告一",
                    "uri", "https://example.com/1", "summary", "摘要一"),
                Map.of("id", "E2", "title", "公告二",
                    "uri", "https://example.com/2", "summary", "摘要二"))));

        var ctx = new TurnContext("local", "s1", "t1", recorder, List.of(),
            ToolLedger.empty(), null, false, 0, () -> false);

        String prompt = ctx.evidencePrompt();
        assertTrue(prompt.contains("[E1]"), prompt);
        assertTrue(prompt.contains("[E2]"), prompt);
        assertTrue(prompt.contains("编号跨轮有效"), prompt);
        assertTrue(prompt.contains("不得改写或重新编号"), prompt);
    }

    @Test
    void noEvidenceMeansEmptyPromptBlock() {
        var store = new SessionStore(new InMemorySessionRepository());
        var ctx = new TurnContext("local", "s1", "t1",
            new SessionRecorder(store, "local", "s1"), List.of(),
            ToolLedger.empty(), null, false, 0, () -> false);

        assertEquals("", ctx.evidencePrompt());
    }
}
