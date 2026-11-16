package com.jujin.agent.runtime.ledger;

import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.event.EventProtocol;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ToolLedgerTest {

    private static EventProtocol.Envelope ledgerEvent(long seq, String id, String text) {
        var d = new LinkedHashMap<String, Object>();
        d.put("turn", 1);
        d.put("evidenceId", id);
        d.put("toolCallId", "call-" + id);
        d.put("tool", "get_quote");
        d.put("args", Map.of("code", "600519"));
        d.put("status", ToolStatus.OK.name());
        d.put("summary", ToolLedger.summarize(text));
        d.put("text", text);
        return new EventProtocol.Envelope(EventProtocol.VERSION, seq, "tool_ledger",
            1_700_000_000_000L + seq, d);
    }

    @Test
    void promptCarriesOnlySummaryAndEvidenceId() {
        String raw = "完整行情原文：现价 1500。".repeat(50) + "RAW-SECRET";
        var ledger = ToolLedger.fromEvents(List.of(ledgerEvent(1, "E1", raw)));

        String prompt = ledger.promptBlock();
        assertTrue(prompt.contains("evidenceId=E1"), prompt);
        assertTrue(prompt.contains("get_quote"), prompt);
        assertTrue(prompt.contains("600519"), prompt);
        assertFalse(prompt.contains("RAW-SECRET"), "原始正文不能进摘要台账");
        assertTrue(prompt.contains("get_tool_evidence"), prompt);
    }

    @Test
    void expansionReturnsTheOriginalEvidence() {
        String raw = "原始结果\n第二行";
        var ledger = ToolLedger.fromEvents(List.of(ledgerEvent(1, "E1", raw)));

        String expanded = ledger.expand("E1");
        assertTrue(expanded.contains(raw), expanded);
        assertTrue(expanded.contains("toolCallId: call-E1"), expanded);
        assertTrue(ledger.find("missing").isEmpty());
    }

    @Test
    void longEvidenceIsClippedWithExplicitLength() {
        String raw = "x".repeat(ToolLedger.MAX_EVIDENCE_CHARS + 10);
        String clipped = ToolLedger.clipEvidence(raw);
        assertTrue(clipped.startsWith("x".repeat(ToolLedger.MAX_EVIDENCE_CHARS)));
        assertTrue(clipped.contains("原长度 " + raw.length() + " 字符"));
    }

    @Test
    void promptKeepsOnlyTheMostRecentEntries() {
        var events = new java.util.ArrayList<EventProtocol.Envelope>();
        for (int i = 1; i <= ToolLedger.MAX_PROMPT_ENTRIES + 2; i++) {
            events.add(ledgerEvent(i, "E" + i, "result " + i));
        }
        String prompt = ToolLedger.fromEvents(events).promptBlock();
        assertFalse(prompt.contains("evidenceId=E1 "), prompt);
        assertTrue(prompt.contains("evidenceId=E" + (ToolLedger.MAX_PROMPT_ENTRIES + 2)), prompt);
    }
}
