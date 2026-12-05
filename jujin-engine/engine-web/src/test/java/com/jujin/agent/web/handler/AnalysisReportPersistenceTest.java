package com.jujin.agent.web.handler;

import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisReportPersistenceTest {

    @Test
    void persistsHtmlAndFindsLatestReport() throws Exception {
        var result = new DiagnosisResult("600519", "贵州茅台", "2026-12-05",
            DiagnosisResult.Decision.BUY, new BigDecimal("80"), "看好",
            List.of(), "", "", "", "", new BigDecimal("20"),
            "", "", "", null, "[]", false, "");

        var path = AnalysisCnDiagnosisHandlers.persistReport(result, "600519", Market.CN, "value");
        assertTrue(path.isPresent());
        assertTrue(path.get().toString().endsWith(".html"));
        var latest = AnalysisCnDiagnosisHandlers.latestReport("600519", Market.CN);
        assertTrue(latest.isPresent());
        assertEquals(path.get().getFileName(), latest.get().getFileName());
        try { java.nio.file.Files.deleteIfExists(path.get()); } catch (Exception ignored) {}
    }
}
