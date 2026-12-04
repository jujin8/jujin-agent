package com.jujin.agent.runtime.ledger;

import com.jujin.agent.runtime.core.ToolFreshness;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.event.EventProtocol;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ToolLedgerTest {

    private static EventProtocol.Envelope ledgerEvent(long seq, String id, String text) {
        return ledgerEvent(seq, id, text, ToolFreshness.UNKNOWN, 1_700_000_000_000L + seq);
    }

    private static EventProtocol.Envelope ledgerEvent(long seq, String id, String text,
                                                      ToolFreshness freshness, long at) {
        var d = new LinkedHashMap<String, Object>();
        d.put("turn", 1);
        d.put("evidenceId", id);
        d.put("toolCallId", "call-" + id);
        d.put("tool", "get_quote");
        d.put("args", Map.of("code", "600519"));
        d.put("status", ToolStatus.OK.name());
        d.put("freshness", freshness.name());
        d.put("summary", ToolLedger.summarize(text));
        d.put("text", text);
        return new EventProtocol.Envelope(EventProtocol.VERSION, seq, "tool_ledger", at, d);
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
    void expansionIsPagedAndCapped() {
        String raw = "0123456789".repeat(1_000);
        var ledger = ToolLedger.fromEvents(List.of(ledgerEvent(1, "E1", raw)));

        String first = ledger.expand("E1", 0, 1_000);
        assertTrue(first.contains("正文分片: 0-1000 / 10000"), first);
        assertTrue(first.contains("offset=1000"), first);
        assertFalse(first.contains(raw), "单次展开必须是分片");

        String second = ledger.expand("E1", 1_000, 1_000);
        assertTrue(second.contains("正文分片: 1000-2000 / 10000"), second);
        assertTrue(second.contains("offset=2000"), second);

        String capped = ledger.expand("E1", 0, 99_999);
        assertTrue(capped.contains("正文分片: 0-8000 / 10000"), capped);
        assertTrue(capped.contains("还有 2000 字符"), capped);
    }

    @Test
    void staleRealtimeSummaryIsSuppressedAndAnnotated() {
        long at = 1_700_000_000_000L;
        var ledger = ToolLedger.fromEvents(List.of(
            ledgerEvent(1, "E1", "现价 1500", ToolFreshness.REALTIME, at)));

        String prompt = ledger.promptBlock(at + 5_000);
        assertTrue(prompt.contains("freshness=REALTIME"), prompt);
        assertTrue(prompt.contains("ttl=0s（必须刷新）"), prompt);
        assertTrue(prompt.contains("state=STALE"), prompt);
        assertFalse(prompt.contains("summary=现价 1500"), "过期实时摘要不能继续当作当前事实");
        assertTrue(prompt.contains("必须重新调用原工具"), prompt);

        String expanded = ledger.expand("E1", 0, 4_000, at + 5_000);
        assertTrue(expanded.contains("state: STALE"), expanded);
        assertTrue(expanded.contains("过期的实时数据"), expanded);
        assertTrue(expanded.contains("现价 1500"), "仍可按需展开做历史核对");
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
