package com.jujin.agent.app;

import com.jujin.agent.runtime.core.ToolFreshness;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.agent.session.SessionStore;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ToolFreshnessHealthTest {

    private static EventProtocol.Envelope event(long seq, String type, long at, Map<String, Object> data) {
        return new EventProtocol.Envelope(EventProtocol.VERSION, seq, type, at, data);
    }

    private static Map<String, Object> ledgerData(String id, ToolFreshness freshness, String text) {
        var d = new LinkedHashMap<String, Object>();
        d.put("evidenceId", id);
        d.put("toolCallId", id);
        d.put("tool", "get_quote");
        d.put("args", Map.of("code", "600519"));
        d.put("status", ToolStatus.OK.name());
        d.put("freshness", freshness.name());
        d.put("summary", "现价 1500");
        d.put("text", text);
        return d;
    }

    @Test
    void aggregatesStaleEvidenceAndAlertsPerSession(@TempDir Path dir) {
        var store = new SessionStore(dir);
        long now = 1_700_000_100_000L;
        store.append("local", "s-critical", event(1, SessionEventType.TOOL_LEDGER.type(),
            now - 60_000, ledgerData("call-old", ToolFreshness.REALTIME, "RAW-QUOTE-SECRET")));
        store.append("local", "s-critical", event(2, SessionEventType.TOOL_FRESHNESS_ALERT.type(),
            now - 30_000, Map.of("severity", "warn", "action", "refresh_required",
                "entries", java.util.List.of(Map.of("evidenceId", "call-old")))));
        store.append("local", "s-healthy", event(1, SessionEventType.TOOL_LEDGER.type(),
            now - 10_000, ledgerData("call-new", ToolFreshness.STATIC, "现价 1600")));

        Map<String, Object> report = new ToolFreshnessHealth(store).report("local", now);
        @SuppressWarnings("unchecked")
        var summary = (Map<String, Object>) report.get("summary");
        assertEquals(2, summary.get("sessions"));
        assertEquals(1, summary.get("critical"));
        assertEquals(0, summary.get("warning"));
        assertEquals(1, summary.get("healthy"));
        assertEquals(1, summary.get("staleEvidence"));
        assertEquals(1, summary.get("staleRealtime"));
        assertEquals(1, summary.get("alerts"));

        @SuppressWarnings("unchecked")
        var rows = (java.util.List<Map<String, Object>>) report.get("sessions");
        assertEquals("critical", rows.get(0).get("status"));
        assertEquals("s-critical", rows.get(0).get("sessionId"));

        String json = JsonUtils.toJson(report);
        assertFalse(json.contains("RAW-QUOTE-SECRET"), "健康报告只带元数据，不带原始正文");
    }
}
