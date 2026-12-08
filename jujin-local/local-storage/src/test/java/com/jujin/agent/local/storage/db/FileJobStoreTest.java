package com.jujin.agent.local.storage.db;

import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.runtime.job.JobStore.Job;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * job 文件存储的四条性质：**可回读、终态不回退、取消只作用于 RUNNING、重启不撒谎**。
 *
 * <p>它们各自对应一次会误导人的失败：进度丢了、取消后又被写成 DONE、
 * 已结束的任务被"取消"、残留 RUNNING 在界面上挂了几天。
 */
class FileJobStoreTest {

    private static Job job(String id, String kind, String state, int pct, String message,
                           Map<String, Object> data) {
        return new Job(id, kind, state, pct, message, data, 0, 0);
    }

    @Test
    void saveRoundTripsUnderRuntimeJobsAndBumpsVersion(@TempDir Path home) throws Exception {
        var store = new FileJobStore(home);
        var first = store.save(job("bt1", "backtest", JobStore.RUNNING, 10, "day 1",
            Map.of("strategyId", "value", "totalDays", 20)));

        assertEquals(1, first.version());
        assertTrue(first.updatedAt() > 0);
        assertTrue(Files.isRegularFile(home.resolve("runtime/jobs/bt1.json")));

        var read = store.get("bt1").orElseThrow();
        assertEquals(JobStore.RUNNING, read.state());
        assertEquals(10, read.percent());
        assertEquals("value", read.data().get("strategyId"));
        assertEquals(20, ((Number) read.data().get("totalDays")).intValue(),
            "嵌套 data 必须原样回读");

        var second = store.save(job("bt1", "backtest", JobStore.RUNNING, 50, "day 10", Map.of()));
        assertEquals(2, second.version(), "每次写入递增版本");
        assertEquals(50, store.get("bt1").orElseThrow().percent());
    }

    @Test
    void latestAndRecentAreOrderedByUpdatedTime(@TempDir Path home) throws Exception {
        var store = new FileJobStore(home);
        store.save(job("a1", "precompute", JobStore.DONE, 100, "done", Map.of()));
        Thread.sleep(5);
        store.save(job("a2", "precompute", JobStore.RUNNING, 30, "factors", Map.of()));
        Thread.sleep(5);
        store.save(job("b1", "batch-score", JobStore.DONE, 100, "completed", Map.of()));

        assertEquals("b1", store.latest(null).orElseThrow().id(), "kind=null 表示不限类型");
        assertEquals("a2", store.latest("precompute").orElseThrow().id());
        assertEquals("a2", store.running("precompute").orElseThrow().id());
        assertEquals(2, store.recent("precompute", 10).size());
        assertEquals(1, store.recent("precompute", 1).size());
        assertEquals("a2", store.recent("precompute", 1).get(0).id());
    }

    @Test
    void cancelOnlyAppliesToRunningJobs(@TempDir Path home) {
        var store = new FileJobStore(home);
        store.save(job("done1", "backtest", JobStore.DONE, 100, "ok", Map.of()));
        store.save(job("run1", "backtest", JobStore.RUNNING, 40, "day 4", Map.of()));

        assertFalse(store.cancel("done1", "取消"), "已结束的任务不能被取消");
        assertFalse(store.cancel("missing", "取消"));
        assertTrue(store.cancel("run1", "已取消：用户主动停止"));
        assertEquals(JobStore.CANCELLED, store.get("run1").orElseThrow().state());
        assertTrue(store.isCancelled("run1"));
        assertEquals(40, store.get("run1").orElseThrow().percent(), "取消不该抹掉进度");
    }

    @Test
    void cancelledJobIsNotOverwrittenByLaterProgress(@TempDir Path home) {
        var store = new FileJobStore(home);
        store.save(job("bt2", "backtest", JobStore.RUNNING, 10, "day 1", Map.of()));
        assertTrue(store.cancel("bt2", "B 副本取消"));

        store.save(job("bt2", "backtest", JobStore.RUNNING, 60, "day 6", Map.of()));
        store.save(job("bt2", "backtest", JobStore.DONE, 100, "跑完了", Map.of()));

        var after = store.get("bt2").orElseThrow();
        assertEquals(JobStore.CANCELLED, after.state(), "取消是终态，执行方的迟到写入不能翻回去");
        assertEquals("B 副本取消", after.message());
    }

    @Test
    void interruptRunningOnlyTouchesMatchingKindAndRunning(@TempDir Path home) {
        var store = new FileJobStore(home);
        store.save(job("r1", "precompute", JobStore.RUNNING, 20, "factors", Map.of()));
        store.save(job("r2", "precompute", JobStore.DONE, 100, "done", Map.of()));
        store.save(job("r3", "backtest", JobStore.RUNNING, 5, "day 1", Map.of()));

        assertEquals(1, store.interruptRunning("precompute", "重启"));
        assertEquals(JobStore.INTERRUPTED, store.get("r1").orElseThrow().state());
        assertEquals(JobStore.DONE, store.get("r2").orElseThrow().state());
        assertEquals(JobStore.RUNNING, store.get("r3").orElseThrow().state(), "不能误伤其他类型");
        assertTrue(store.running("precompute").isEmpty());
    }

    /** 启动清理可能把"其实还活着"的任务误标成 INTERRUPTED，取消不能被它挡住。 */
    @Test
    void cancelStillWorksAfterInterrupt(@TempDir Path home) {
        var store = new FileJobStore(home);
        store.save(job("r4", "backtest", JobStore.RUNNING, 30, "day 3", Map.of()));
        store.interruptRunning("backtest", "重启清理");

        assertTrue(store.cancel("r4", "用户取消"));
        assertEquals(JobStore.CANCELLED, store.get("r4").orElseThrow().state());
    }

    @Test
    void corruptFileIsSkippedInsteadOfBreakingTheWholeList(@TempDir Path home) throws Exception {
        var store = new FileJobStore(home);
        store.save(job("ok1", "backtest", JobStore.RUNNING, 5, "day 1", Map.of()));
        Files.writeString(home.resolve("runtime/jobs/broken.json"), "{not json");

        assertTrue(store.get("broken").isEmpty());
        assertEquals(1, store.recent("backtest", 10).size());
    }
}
