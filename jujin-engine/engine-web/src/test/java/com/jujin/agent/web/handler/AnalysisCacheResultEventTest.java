package com.jujin.agent.web.handler;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 缓存命中重放的 result 事件也要带校准字段，否则 TUI/前端只能显示原始置信度。 */
class AnalysisCacheResultEventTest {

    @Test
    void cacheResultCarriesCalibrationFields() {
        var cached = new LinkedHashMap<String, Object>();
        cached.put("code", "600519");
        cached.put("name", "贵州茅台");
        cached.put("date", "2026-11-17");
        cached.put("decision", "BUY");
        cached.put("confidence", 70);
        cached.put("calibratedConfidence", 64);
        cached.put("calibrationApplied", true);
        cached.put("calibrationSamples", 24);
        cached.put("position", 5);

        Map<String, Object> event = AnalysisCnDiagnosisHandlers.cacheResultEvent(cached);
        @SuppressWarnings("unchecked")
        Map<String, Object> extra = (Map<String, Object>) event.get("extra");

        assertEquals(70, extra.get("confidence"));
        assertEquals(64, extra.get("calibratedConfidence"));
        assertEquals(true, extra.get("calibrationApplied"));
        assertEquals(24, extra.get("calibrationSamples"));
    }
}
