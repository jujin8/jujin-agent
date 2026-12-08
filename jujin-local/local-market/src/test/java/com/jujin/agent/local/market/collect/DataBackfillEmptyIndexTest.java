package com.jujin.agent.local.market.collect;

import com.jujin.agent.runtime.job.JobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DataBackfillEmptyIndexTest {

    @TempDir
    Path home;

    private static DataBackfillService service(Path home, JobStore jobs) {
        return new DataBackfillService(home, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, jobs);
    }

    @Test
    void emptyStockIndexFailsReadablyAndCanBeRetried() {
        var svc = service(home, null);

        var first = assertThrows(IllegalArgumentException.class,
            () -> svc.start(Set.of("periods"), null, null, false));
        assertTrue(first.getMessage().contains("股票列表尚未加载"), first.getMessage());
        assertFalse(svc.isRunning(), "不能留下永久 RUNNING");
        assertEquals("idle", svc.loadProgress().status);

        assertThrows(IllegalArgumentException.class,
            () -> svc.start(Set.of("periods"), null, null, false),
            "索引仍为空时下一次启动也应给出同一可读错误，而不是 running");
    }

    @Test
    void sharedRunningJobIsNotCancelledJustBecauseThisCopyIsIdle() {
        var jobs = new FakeJobStore();
        jobs.save(new JobStore.Job("remote", "data-backfill", JobStore.RUNNING, 0,
            "running", Map.of(), System.currentTimeMillis(), 0));
        var svc = service(home, jobs);

        assertTrue(svc.isRunning(), "共享 RUNNING 可能是另一副本在跑，不能擅自取消");
        assertFalse(jobs.cancelled);
    }

    private static final class FakeJobStore implements JobStore {
        private final List<Job> jobs = new ArrayList<>();
        boolean cancelled;

        @Override public Job save(Job job) { jobs.add(job); return job; }
        @Override public Optional<Job> get(String id) {
            return jobs.stream().filter(j -> j.id().equals(id)).findFirst();
        }
        @Override public Optional<Job> latest(String kind) {
            return jobs.stream().filter(j -> j.kind().equals(kind)).reduce((a, b) -> b);
        }
        @Override public List<Job> recent(String kind, int limit) {
            var out = new ArrayList<Job>();
            for (var j : jobs) if (j.kind().equals(kind)) out.add(j);
            return out.size() <= limit ? out : out.subList(out.size() - limit, out.size());
        }
        @Override public boolean cancel(String id, String reason) { cancelled = true; return true; }
        @Override public boolean isCancelled(String id) { return cancelled; }
        @Override public int interruptRunning(String kind, String reason) { return 0; }
    }
}
