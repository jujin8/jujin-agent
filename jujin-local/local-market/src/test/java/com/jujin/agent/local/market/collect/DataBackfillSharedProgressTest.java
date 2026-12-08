package com.jujin.agent.local.market.collect;

import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.FileJobStore;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回填进度的跨副本可见性：本副本没有进度文件时读共享 job；
 * 本副本文件更新时以文件为准（正在跑的副本写得更勤）。
 */
class DataBackfillSharedProgressTest {

    private static DataBackfillService service(Path home, JobStore jobs) {
        return new DataBackfillService(home, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, jobs);
    }

    private static DataBackfillService.BackfillProgress progress(String status) {
        var p = new DataBackfillService.BackfillProgress();
        p.status = status;
        p.startedAt = "2026-11-18T01:00:00Z";
        p.floorDate = "2015-01-01";
        p.windowDays = 730;
        var w = new KlineWindowProgress();
        w.start = "2025-11-20";
        w.end = "2026-11-19";
        w.status = "running";
        w.completed = 10;
        w.total = 100;
        w.skipped = 2;
        w.failed = 1;
        w.cursor = "600519";
        p.klineWindows.add(w);
        var phase = new DataBackfillService.PhaseProgress();
        phase.status = "running";
        phase.completed = 120;
        phase.total = 5534;
        p.phases.put("kline_daily", phase);
        return p;
    }

    @Test
    void sharedJobIsVisibleWithoutLocalFile(@TempDir Path home) {
        var jobs = new FileJobStore(home);
        var running = progress("running");
        jobs.save(new JobStore.Job("backfill-remote", "data-backfill", JobStore.RUNNING, 0,
            "running", Map.of("progress", running.toJson()), 0, 0));

        var svc = service(home, jobs);
        var loaded = svc.loadProgress();

        assertEquals("running", loaded.status, "B 必须能查到 A 的回填进度");
        assertEquals(5534, loaded.phases.get("kline_daily").total);
        assertEquals(1, loaded.klineWindows.size());
        assertEquals("600519", loaded.klineWindows.get(0).cursor);
        assertEquals(730, loaded.windowDays);
        assertEquals("2015-01-01", loaded.floorDate);
        assertNull(loaded.completedAt, "运行中的进度不应有完成时间");
        assertTrue(svc.isRunning(), "共享 job 是 RUNNING，B 也应收敛为 running");

        assertTrue(jobs.cancel("backfill-remote", "B 取消"));
        assertFalse(svc.isRunning(), "取消后 running 必须为 false");
    }

    @Test
    void newerLocalFileWinsOverOlderSharedJob(@TempDir Path home) throws Exception {
        var jobs = new FileJobStore(home);
        jobs.save(new JobStore.Job("backfill-old", "data-backfill", JobStore.DONE, 100,
            "completed", Map.of("progress", progress("completed").toJson()), 0, 0));

        var file = home.resolve(StoragePaths.RUNTIME_BACKFILL);
        Files.createDirectories(file.getParent());
        Thread.sleep(5);
        Files.writeString(file, JsonUtils.toJson(progress("cancelled").toJson()));

        assertEquals("cancelled", service(home, jobs).loadProgress().status,
            "正在跑的副本写文件更勤，不能被共享状态里更旧的一轮覆盖");
    }
}
