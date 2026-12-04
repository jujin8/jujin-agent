package com.jujin.agent.scheduler;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** local 任务锁：同 owner 也不能重入、过期可接管、旧 RUNNING 标中断。 */
class InMemorySchedulerJobsTest {

    @Test
    void activeLockRejectsEveryoneUntilFinishedOrExpired() throws Exception {
        var jobs = new InMemorySchedulerJobs();
        assertTrue(jobs.tryStart("collect", "r1", "A", 60_000));
        assertFalse(jobs.tryStart("collect", "r2", "A", 60_000),
            "同一 owner 也不能并发重入");
        assertFalse(jobs.tryStart("collect", "r2", "B", 60_000));

        jobs.finish("collect", "r1", "A", "OK", null);
        assertTrue(jobs.tryStart("collect", "r2", "B", 60_000));
        assertEquals("B", jobs.latest("collect").orElseThrow().owner());

        assertTrue(jobs.tryStart("batch", "r3", "A", 1));
        Thread.sleep(10);
        assertTrue(jobs.tryStart("batch", "r4", "B", 60_000));
        var r3 = jobs.recent(10).stream()
            .filter(r -> r.runId().equals("r3")).findFirst().orElseThrow();
        assertEquals("INTERRUPTED", r3.status(), "锁过期说明旧进程已死，旧 run 不能装成运行中");
        assertNotNull(r3.finishedAt());
        assertEquals("RUNNING", jobs.latest("batch").orElseThrow().status());
        jobs.finish("batch", "r4", "B", "OK", null);
        assertEquals("OK", jobs.latest("batch").orElseThrow().status());
    }
}
