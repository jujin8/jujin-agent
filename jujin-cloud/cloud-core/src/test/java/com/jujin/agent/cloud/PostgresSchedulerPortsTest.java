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

    /**
     * tryStart 三步（抢锁 / 标旧 run INTERRUPTED / 写新 RUNNING）必须同事务：
     * 写新 run 失败时锁不能已被换 owner，旧 run 也不能被标成 INTERRUPTED。
     */
    @Test
    void tryStartRollsBackLockAndOldRunWhenInsertFails() {
        var database = db();
        var jobs = new PostgresSchedulerJobs(database);
        String job = "it-job-atomic-" + System.nanoTime();
        assertTrue(jobs.tryStart(job, "r1", "replica-A", 1));
        database.db().execute("UPDATE cloud_scheduler_job_lock SET expires_at = 0 WHERE job = ?", job);
        database.db().execute("CREATE OR REPLACE FUNCTION fail_sched_run() RETURNS trigger AS $$ "
            + "BEGIN IF NEW.job LIKE 'it-job-atomic-%' THEN "
            + "RAISE EXCEPTION 'simulated crash'; END IF; RETURN NEW; END; $$ LANGUAGE plpgsql");
        database.db().execute("CREATE TRIGGER fail_sched_run BEFORE INSERT ON cloud_scheduler_run "
            + "FOR EACH ROW EXECUTE FUNCTION fail_sched_run()");
        try {
            assertThrows(RuntimeException.class,
                () -> jobs.tryStart(job, "r2", "replica-B", 60_000));

            var lockOwner = database.db().query(
                "SELECT owner FROM cloud_scheduler_job_lock WHERE job = ?", job)
                .one(String.class).orElse(null);
            assertEquals("replica-A", lockOwner, "抢锁必须随整体回滚");
            var old = jobs.recent(20).stream()
                .filter(r -> r.job().equals(job) && r.runId().equals("r1"))
                .findFirst().orElseThrow();
            assertEquals("RUNNING", old.status(), "旧 run 不能被单独标成 INTERRUPTED");
        } finally {
            database.db().execute("DROP TRIGGER IF EXISTS fail_sched_run ON cloud_scheduler_run");
            database.db().execute("DROP FUNCTION IF EXISTS fail_sched_run()");
        }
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
