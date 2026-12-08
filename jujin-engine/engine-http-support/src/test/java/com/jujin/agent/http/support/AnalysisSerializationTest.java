package com.jujin.agent.http.support;

import com.jujin.agent.assess.core.DiagnosisEvent;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisSerializationTest {

    @Test
    void eventMapIncludesExtraOnlyWhenPresent() {
        var withExtra = AnalysisSerialization.Serialize.eventMap(new DiagnosisEvent(
            "pm", "done", "经理", "ok", 90, Map.of("sentiment", "bull")));
        assertEquals("pm", withExtra.get("node"));
        assertEquals("done", withExtra.get("status"));
        assertEquals(90, withExtra.get("progress"));
        assertTrue(withExtra.containsKey("extra"));

        var without = AnalysisSerialization.Serialize.eventMap(DiagnosisEvent.start("pm", "经理", 1));
        assertFalse(without.containsKey("extra"));
    }

    @Test
    void decodeHandlesPercentEncoding() {
        assertEquals("茅台", AnalysisSerialization.Serialize.decode("%E8%8C%85%E5%8F%B0"));
        assertEquals("600519.SH", AnalysisSerialization.Serialize.decode("600519.SH"));
    }
}
