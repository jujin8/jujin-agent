package com.jujin.agent.cloud;

import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.scheduler.PostgresSchedulerJobs;
import com.jujin.agent.cloud.store.scheduler.PostgresSchedulerLease;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 真实 PostgreSQL：调度选主租约与任务锁/run 账本。 */
class PostgresSchedulerPortsTest {

    private CloudDatabase database;

    @AfterEach
    void cleanup() {
        if (database != null) database.close();
        PostgresTestSupport.clear();
    }

    private CloudDatabase db() {
        PostgresTestSupport.configure();
        database = new CloudDatabase(
            SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties()));
        return database;
    }

    @Test
    void schedulerLeaseIsExclusiveAndTakeoverAfterExpiry() throws Exception {
        var lease = new PostgresSchedulerLease(db(), "it-" + System.nanoTime());
        assertTrue(lease.tryAcquire("replica-A", 60_000));
        assertFalse(lease.tryAcquire("replica-B", 60_000));
        assertTrue(lease.renew("replica-A", 60_000));
        assertEquals("replica-A", lease.owner().orElseThrow());

        lease.release("replica-A");
        assertTrue(lease.tryAcquire("replica-B", 500));
        assertFalse(lease.tryAcquire("replica-A", 60_000), "active lease 不能被抢");
        Thread.sleep(600);
        assertTrue(lease.tryAcquire("replica-A", 60_000), "过期租约必须可接管");
        lease.release("replica-A");
    }

    @Test
    void jobLockPreventsDuplicateRunsAndKeepsCrossReplicaLedger() throws Exception {
        var jobs = new PostgresSchedulerJobs(db());
        String job = "it-job-" + System.nanoTime();

        assertTrue(jobs.tryStart(job, "r1", "replica-A", 60_000));
        assertFalse(jobs.tryStart(job, "r2", "replica-B", 60_000),
            "同一任务不能在两副本并发执行");
        assertTrue(jobs.renew(job, "replica-A", 60_000));
        jobs.finish(job, "r1", "replica-A", "OK", null);

        var first = jobs.latest(job).orElseThrow();
        assertEquals("OK", first.status());
        assertNotNull(first.finishedAt());

        assertTrue(jobs.tryStart(job, "r2", "replica-B", 1));
        Thread.sleep(10);
        assertTrue(jobs.tryStart(job, "r3", "replica-A", 60_000));

        var stale = jobs.recent(20).stream()
            .filter(r -> r.job().equals(job) && r.runId().equals("r2"))
            .findFirst().orElseThrow();
        assertEquals("INTERRUPTED", stale.status(), "锁过期说明旧副本已死，旧 run 必须标中断");
        assertNotNull(stale.finishedAt());

        jobs.finish(job, "r3", "replica-A", "FAILED", "boom");
        var latest = jobs.latest(job).orElseThrow();
        assertEquals("FAILED", latest.status());
        assertEquals("boom", latest.error());
        assertTrue(jobs.recent(5).stream().anyMatch(r -> r.job().equals(job)));
    }
}
