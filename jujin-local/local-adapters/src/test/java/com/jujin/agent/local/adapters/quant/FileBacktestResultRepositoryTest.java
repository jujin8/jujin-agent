package com.jujin.agent.local.adapters.quant;

import com.jujin.agent.quant.backtest.BacktestConfig;
import com.jujin.agent.quant.backtest.BacktestMetrics;
import com.jujin.agent.quant.backtest.BacktestResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回测结果必须**留下"这一跑的输入是不是干净"的证据**。
 *
 * <p>实时补算只改内存、不回写 H2（2026-10-15 的可复现性修复）—— 代价是：
 * 同一组参数跑两次，若其中一次的因子是现算的，收益本来就会不同。
 * 这件事以前只出现在日志里，日志会滚掉，于是"结果变了"无从解释。
 * 现在它跟着 runId 写进结果文件与运行日志。
 */
class FileBacktestResultRepositoryTest {

    private static BacktestResult result() {
        var cfg = new BacktestConfig(LocalDate.of(2024, 1, 2), LocalDate.of(2024, 3, 29),
            100_000, 0.001, 0.0003, 0.002, "000300", 5.0, 0.00001, Map.of());
        var metrics = new BacktestMetrics(
            0.1, 0.2, 0.05, 0.05, 1.1, 1.0, -0.08, 2.5,
            0.5, 1.4, 12, 0.6, 0.1, 60, 8);
        return new BacktestResult(cfg, "value", List.of(), metrics);
    }

    @Test
    void diagnosticsAreWrittenIntoResultFileAndLog(@TempDir Path dir) throws Exception {
        var serializer = new FileBacktestResultRepository(dir);
        serializer.persist(result(), "run-1", Map.of(
            "realtimeSupplementUsed", true,
            "realtimeSupplementedStocks", 37,
            "realtimeSupplementedDays", 3));

        var out = dir.resolve("outputs").resolve("backtest");
        assertTrue(Files.isDirectory(out), "输出目录应被创建: " + out);
        var verFile = Files.list(out)
            .filter(p -> p.getFileName().toString().contains("run-1"))
            .findFirst().orElseThrow();
        var json = Files.readString(verFile);
        assertTrue(json.contains("\"diagnostics\""), "结果文件必须带 diagnostics: " + json);
        assertTrue(json.contains("\"realtimeSupplementedStocks\":37"), json);

        var log = Files.readString(out.resolve("log.jsonl"));
        assertTrue(log.contains("\"realtimeSupplementedStocks\":37"), log);
        assertTrue(log.contains("\"realtimeSupplementedDays\":3"), log);
    }

    /** 反例：没补算的一跑，诊断里不该出现"用过了"。 */
    @Test
    void cleanRunRecordsZeroSupplement(@TempDir Path dir) throws Exception {
        var serializer = new FileBacktestResultRepository(dir);
        serializer.persist(result(), "run-2", Map.of(
            "realtimeSupplementUsed", false,
            "realtimeSupplementedStocks", 0,
            "realtimeSupplementedDays", 0));

        var out = dir.resolve("outputs").resolve("backtest");
        var log = Files.readString(out.resolve("log.jsonl"));
        assertTrue(log.contains("\"realtimeSupplementedStocks\":0"), log);
    }

    @Test
    void latestPrefersNewerResultOverStaleLegacyFile(@TempDir Path dir) throws Exception {
        var out = dir.resolve("outputs").resolve("backtest");
        Files.createDirectories(out);
        var legacy = out.resolve("latest_result.json");
        Files.writeString(legacy, "{\"strategyId\":\"legacy\"}");
        assertTrue(legacy.toFile().setLastModified(1_000_000L));

        var serializer = new FileBacktestResultRepository(dir);
        serializer.persist(result(), "run-new");

        assertEquals("value", serializer.latest().orElseThrow().getString("strategyId"),
            "旧 latest_result.json 不能遮住新写入的 latest_<strategy>_result.json");
    }

    @Test
    void recentReturnsLatestBoundedJsonLines(@TempDir Path dir) throws Exception {
        var serializer = new FileBacktestResultRepository(dir);
        for (int i = 1; i <= 4; i++) serializer.persist(result(), "run-" + i);
        var out = dir.resolve("outputs").resolve("backtest");
        Files.writeString(out.resolve("log.jsonl"), "\n",
            java.nio.file.StandardOpenOption.APPEND);

        var recent = serializer.recent(2);
        assertEquals(2, recent.size());
        assertEquals("run-4", recent.get(0).getString("runId"));
        assertEquals("run-3", recent.get(1).getString("runId"));
        assertTrue(serializer.recent(0).isEmpty());
    }

    /** 兼容：不传诊断的旧调用仍然能落盘（不能因为新字段把老路径打死）。 */
    @Test
    void legacyCallStillPersists(@TempDir Path dir) {
        var serializer = new FileBacktestResultRepository(dir);
        assertDoesNotThrow(() -> serializer.persist(result(), "run-3"));
        assertTrue(Files.exists(
            dir.resolve("outputs").resolve("backtest").resolve("latest_value_result.json")));
    }
}
