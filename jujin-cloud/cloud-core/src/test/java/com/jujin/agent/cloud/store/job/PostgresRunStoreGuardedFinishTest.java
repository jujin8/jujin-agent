package com.jujin.agent.cloud.store.job;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.agent.runtime.run.RunLease;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** postgres run 终态写的队列租约 fencing：旧 worker 失租后不能覆盖终态。 */
class PostgresRunStoreGuardedFinishTest {

    private CloudDatabase db;
    private PostgresRunStore runs;
    private PostgresRunJobQueue queue;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        runs = new PostgresRunStore(db);
        queue = new PostgresRunJobQueue(db);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void guardedFinishSucceedsWhileQueueLeaseIsOwned() {
        var kind = "test.guard.ok." + System.nanoTime();
        var run = runs.create(kind, "acct", "guarded ok");
        assertTrue(queue.enqueue(new RunJobDispatch.Job(run.id(), kind, "acct",
            Map.of("code", "600519"))));
        var claimed = queue.claim("worker-a", kind, Duration.ofSeconds(30)).orElseThrow();
        runs.markRunning(run.id());

        assertTrue(runs.finishGuarded(run.id(), RunStatus.SUCCEEDED, "ok", null,
            new RunLease("worker-a", claimed.attempts())));
        var done = runs.get(run.id()).orElseThrow();
        assertEquals(RunStatus.SUCCEEDED, done.status());
        assertNotNull(done.finishedAt());
    }

    @Test
    void guardedFinishRejectsWrongOwnerAttemptExpiredLeaseAndAllowsNewOwner() {
        var kind = "test.guard.fence." + System.nanoTime();
        var run = runs.create(kind, "acct", "guarded fence");
        assertTrue(queue.enqueue(new RunJobDispatch.Job(run.id(), kind, "acct",
            Map.of("code", "600519"))));
        var first = queue.claim("worker-a", kind, Duration.ofSeconds(30)).orElseThrow();
        runs.markRunning(run.id());

        assertFalse(runs.finishGuarded(run.id(), RunStatus.SUCCEEDED, "wrong owner", null,
            new RunLease("worker-b", first.attempts())));
        assertEquals(RunStatus.RUNNING, runs.get(run.id()).orElseThrow().status());

        assertFalse(runs.finishGuarded(run.id(), RunStatus.SUCCEEDED, "wrong attempt", null,
            new RunLease("worker-a", first.attempts() + 1)));
        assertEquals(RunStatus.RUNNING, runs.get(run.id()).orElseThrow().status());

        // 租约已过期但尚未被重领：旧 worker 同样不能写终态。
        db.db().execute("UPDATE cloud_run_job SET lease_until = ? WHERE run_id = ?",
            System.currentTimeMillis() - 1_000, run.id().value());
        assertFalse(runs.finishGuarded(run.id(), RunStatus.SUCCEEDED, "expired", null,
            new RunLease("worker-a", first.attempts())));
        assertEquals(RunStatus.RUNNING, runs.get(run.id()).orElseThrow().status());

        var takeover = queue.claim("worker-b", kind, Duration.ofSeconds(30)).orElseThrow();
        assertTrue(takeover.attempts() > first.attempts());
        assertFalse(runs.finishGuarded(run.id(), RunStatus.SUCCEEDED, "old owner", null,
            new RunLease("worker-a", first.attempts())),
            "新 owner 接管后旧 owner 的终态写入必须被拒绝");
        assertTrue(runs.finishGuarded(run.id(), RunStatus.SUCCEEDED, "new owner", null,
            new RunLease("worker-b", takeover.attempts())));
        assertEquals(RunStatus.SUCCEEDED, runs.get(run.id()).orElseThrow().status());
    }

    @Test
    void guardedFinishDoesNotOverwriteAlreadyTerminalRun() {
        var kind = "test.guard.terminal." + System.nanoTime();
        var run = runs.create(kind, "acct", "guarded terminal");
        assertTrue(queue.enqueue(new RunJobDispatch.Job(run.id(), kind, "acct",
            Map.of("code", "600519"))));
        var claimed = queue.claim("worker-a", kind, Duration.ofSeconds(30)).orElseThrow();
        runs.finish(run.id(), RunStatus.FAILED, null, "boom");

        assertFalse(runs.finishGuarded(run.id(), RunStatus.SUCCEEDED, "late success", null,
            new RunLease("worker-a", claimed.attempts())));
        var current = runs.get(run.id()).orElseThrow();
        assertEquals(RunStatus.FAILED, current.status());
        assertEquals("boom", current.error());
    }
}
