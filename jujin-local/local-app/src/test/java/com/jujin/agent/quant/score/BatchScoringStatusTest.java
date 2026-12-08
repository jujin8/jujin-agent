package com.jujin.agent.quant.score;

import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.local.storage.db.FileJobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchScoringStatusTest {

    @Test
    void loadLatestRestoresTotalScoredFromDisk(@TempDir Path home) throws Exception {
        var date = java.time.LocalDate.of(2026, 11, 13);
        var dir = home.resolve("outputs/batch").resolve(date.toString());
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("scores.jsonl"), """
            {"code":"600519","name":"贵州茅台","industry":"","techScore":80,"fundamentalScore":70}
            {"code":"000858","name":"五粮液","industry":"","techScore":79,"fundamentalScore":69}
            """);
        var link = home.resolve("outputs/batch/latest");
        Files.createSymbolicLink(link, dir.getFileName());

        var service = new BatchScoringService(new com.jujin.agent.local.adapters.quant.FileBatchScoreRepository(home), null, null, List.of());
        var status = service.getLastStatus();

        assertEquals(date, status.date());
        assertEquals("completed", status.status());
        assertEquals(2, status.totalScored(), "重启后不能把 totalScored 硬编码成 0");
        assertEquals(2, status.topCount());
    }

    @Test
    void danglingLatestLinkReportsIdleNotCompletedZero(@TempDir Path home) throws Exception {
        var link = home.resolve("outputs/batch/latest");
        Files.createDirectories(link.getParent());
        Files.createSymbolicLink(link, Path.of("2026-11-13"));

        var status = new BatchScoringService(new com.jujin.agent.local.adapters.quant.FileBatchScoreRepository(home), null, null, List.of()).getLastStatus();

        assertEquals("idle", status.status());
        assertEquals(0, status.totalScored());
    }

    /** 提交在 A、查询在 B：B 的状态与 running 标志都必须来自共享 job。 */
    @Test
    void sharedJobDrivesStatusAndRunningFlag(@TempDir Path home) {
        var jobs = new FileJobStore(home);
        jobs.save(new JobStore.Job("batch-remote", "batch-score", JobStore.RUNNING, 0,
            "running", Map.of("date", "2026-11-13", "totalScored", 0, "topCount", 0), 0, 0));
        var service = new BatchScoringService(new com.jujin.agent.local.adapters.quant.FileBatchScoreRepository(home), null, null, List.of(), jobs);

        assertTrue(service.isRunning(), "B 必须知道 A 正在跑");
        assertEquals("running", service.getLastStatus().status());

        assertTrue(jobs.cancel("batch-remote", "B 取消"));
        assertEquals("cancelled", service.getLastStatus().status());
        assertFalse(service.isRunning());
    }

    /** 共享的完成状态要带回 totalScored（本副本没有内存状态时也不能显示 0）。 */
    @Test
    void sharedCompletedJobRestoresTotalScored(@TempDir Path home) {
        var jobs = new FileJobStore(home);
        jobs.save(new JobStore.Job("batch-done", "batch-score", JobStore.DONE, 100,
            "completed", Map.of("date", "2026-11-13", "totalScored", 5534, "topCount", 0), 0, 0));

        var status = new BatchScoringService(new com.jujin.agent.local.adapters.quant.FileBatchScoreRepository(home), null, null, List.of(), jobs).getLastStatus();

        assertEquals("completed", status.status());
        assertEquals(5534, status.totalScored());
    }
}
