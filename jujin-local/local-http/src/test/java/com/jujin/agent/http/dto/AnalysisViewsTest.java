package com.jujin.agent.http.dto;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 账本索引行 → 读模型的映射口径。 */
class AnalysisViewsTest {

    @Test
    void mapsIndexRowAndDropsInternalFingerprint() {
        var row = new LinkedHashMap<String, Object>();
        row.put("code", "600519");
        row.put("name", "贵州茅台");
        row.put("date", "2026-11-18");
        row.put("decision", "BUY");
        row.put("confidence", 80);
        row.put("calibratedConfidence", 76);
        row.put("calibrationApplied", true);
        row.put("calibrationSamples", 42);
        row.put("position", 30);
        row.put("reasoning", "估值切换");
        row.put("investStyle", "value");
        row.put("timestamp", "2026-11-18T09:30:00Z");
        row.put("_fingerprint", "fp-1");
        row.put("analystReports", "[...]");

        var view = AnalysisViews.historyRow(row);

        assertEquals("600519", view.code());
        assertEquals(80, view.confidence());
        assertEquals(Boolean.TRUE, view.calibrationApplied());
        assertEquals("value", view.investStyle());
        // 读模型里没有内部缓存键与完整结果字段
        assertFalse(view.toString().contains("fp-1"));
        assertFalse(view.toString().contains("analystReports"));
    }

    @Test
    void toleratesMissingAndStringNumbers() {
        var row = new LinkedHashMap<String, Object>();
        row.put("code", "AAPL");
        row.put("confidence", "63");
        row.put("position", null);

        var view = AnalysisViews.historyRow(row);

        assertEquals(63, view.confidence(), "字符串数字按数字解析");
        assertNull(view.position());
        assertNull(view.decision());
        assertNull(view.calibrationApplied());
        assertNull(view.reasoning());
    }
}
