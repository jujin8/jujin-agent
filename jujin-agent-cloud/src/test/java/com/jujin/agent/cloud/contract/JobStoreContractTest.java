package com.jujin.agent.cloud.contract;

import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.runtime.job.JobStore.Job;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link JobStore} 的端口契约 —— local 文件与 Postgres 跑同一组行为。
 *
 * <p>长任务状态是跨副本可观察面；取消/中断/版本递增的语义在两个实现之间必须一致，
 * 否则同一个任务在 local 与 cloud 上会给出不同终态。
 */
abstract class JobStoreContractTest {

    protected abstract JobStore store();

    private static String kind() {
        return "contract-" + System.nanoTime();
    }

    private static Job job(String id, String kind, String state, int percent) {
        return new Job(id, kind, state, percent, "msg", Map.of("k", "v"), 0, 0);
    }

    @Test
    void saveGetAndRunning() {
        String kind = kind();
        var saved = store().save(job("job-" + System.nanoTime(), kind, JobStore.RUNNING, 10));

        assertEquals(1, saved.version(), "首次写入版本从 1 开始");
        assertEquals(JobStore.RUNNING, store().get(saved.id()).orElseThrow().state());
        assertEquals(saved.id(), store().running(kind).orElseThrow().id());
        assertEquals("v", store().get(saved.id()).orElseThrow().data().get("k"));
    }

    @Test
    void saveBumpsVersionAndKeepsLatestProgress() {
        String kind = kind();
        String id = "job-" + System.nanoTime();
        store().save(job(id, kind, JobStore.RUNNING, 10));
        var second = store().save(job(id, kind, JobStore.RUNNING, 50));

        assertEquals(2, second.version());
        assertEquals(50, store().get(id).orElseThrow().percent());
    }

    @Test
    void latestAndRecentUseUpdatedTime() throws Exception {
        String kind = kind();
        String first = "job-" + System.nanoTime();
        store().save(job(first, kind, JobStore.DONE, 100));
        Thread.sleep(5);
        String second = "job-" + System.nanoTime();
        store().save(job(second, kind, JobStore.RUNNING, 30));

        assertEquals(second, store().latest(kind).orElseThrow().id());
        assertEquals(1, store().recent(kind, 1).size());
        assertEquals(second, store().recent(kind, 1).get(0).id());
    }

    @Test
    void cancelOnlyAppliesToRunning() {
        String kind = kind();
        var done = store().save(job("job-" + System.nanoTime(), kind, JobStore.DONE, 100));
        assertFalse(store().cancel(done.id(), "x"), "终态不能取消");

        var running = store().save(job("job-" + System.nanoTime(), kind, JobStore.RUNNING, 20));
        assertTrue(store().cancel(running.id(), "用户取消"));
        assertEquals(JobStore.CANCELLED, store().get(running.id()).orElseThrow().state());
        assertFalse(store().cancel(running.id(), "再取消"));
    }

    @Test
    void cancelledIsTerminal() {
        String kind = kind();
        var running = store().save(job("job-" + System.nanoTime(), kind, JobStore.RUNNING, 20));
        assertTrue(store().cancel(running.id(), "取消"));

        store().save(job(running.id(), kind, JobStore.DONE, 100));
        assertEquals(JobStore.CANCELLED, store().get(running.id()).orElseThrow().state(),
            "取消后的迟到写入不能把状态翻回 DONE");
    }

    @Test
    void interruptOnlyMatchesTheGivenKind() {
        String kindA = kind();
        String kindB = kind();
        var a = store().save(job("job-" + System.nanoTime(), kindA, JobStore.RUNNING, 10));
        var b = store().save(job("job-" + System.nanoTime(), kindB, JobStore.RUNNING, 10));

        assertTrue(store().interruptRunning(kindA, "重启") >= 1);

        assertEquals(JobStore.INTERRUPTED, store().get(a.id()).orElseThrow().state());
        assertEquals(JobStore.RUNNING, store().get(b.id()).orElseThrow().state(), "不能误伤其他 kind");
    }

    @Test
    void cancelStillWorksAfterInterrupt() {
        String kind = kind();
        var running = store().save(job("job-" + System.nanoTime(), kind, JobStore.RUNNING, 10));
        store().interruptRunning(kind, "重启清理");

        assertTrue(store().cancel(running.id(), "取消被误标的残留"));
        assertEquals(JobStore.CANCELLED, store().get(running.id()).orElseThrow().state());
    }
}
