package com.jujin.agent.http.handler;

import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.config.StorageLayout;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisReportPersistenceTest {

    @TempDir
    static Path testRoot;

    @BeforeAll
    static void isolateStorage() {
        try {
            StoragePaths.install(new StorageLayout(
                testRoot.resolve("home"), testRoot.resolve("app"), testRoot.resolve("data"),
                StorageLayout.HomeSource.DEFAULT_HOME, StorageLayout.DataSource.APP_DATA));
        } catch (IllegalStateException alreadyInstalled) {
            // suite-wide test layout was installed by another test in this fork
        }
    }

    @Test
    void persistsHtmlAndFindsLatestReport() throws Exception {
        var result = new DiagnosisResult("600519", "贵州茅台", "2026-12-05",
            DiagnosisResult.Decision.BUY, new BigDecimal("80"), "看好",
            List.of(), "", "", "", "", new BigDecimal("20"),
            "", "", "", null, "[]", false, "");

        var path = DiagnoseCnHandlers.persistReport(result, "600519", Market.CN, "value");
        assertTrue(path.isPresent());
        assertTrue(path.get().toString().endsWith(".html"));
        var latest = DiagnoseCnHandlers.latestReport("600519", Market.CN);
        assertTrue(latest.isPresent());
        assertEquals(path.get().getFileName(), latest.get().getFileName());
        try { java.nio.file.Files.deleteIfExists(path.get()); } catch (Exception ignored) {}
    }
}
