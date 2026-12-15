package com.jujin.agent.cloud.store.job;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.agent.runtime.run.RunLease;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Postgres durable run queue 的领取、租约与完成语义。 */
class PostgresRunJobQueueTest {

    private CloudDatabase db;
    private RunStore runs;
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
    void enqueueClaimHeartbeatAndComplete() {
        String kind = "test.queue." + System.nanoTime();
        var run = runs.create(kind, "queue-test-" + System.nanoTime(), "queue");
        var job = new RunJobDispatch.Job(run.id(), kind,
            "acct", Map.of("code", "600519", "market", "CN"));

        assertTrue(queue.enqueue(job));
        var claimed = queue.claim("worker-a", kind, Duration.ofSeconds(30))
            .orElseThrow();
        assertEquals(run.id(), claimed.job().runId());
        assertEquals("600519", claimed.job().payload().get("code"));
        assertEquals(1, claimed.attempts());

        var lease = new RunLease("worker-a", claimed.attempts());
        assertTrue(queue.heartbeat(run.id(), lease, Duration.ofSeconds(30)));
        assertTrue(queue.complete(run.id(), lease));
        assertTrue(queue.claim("worker-b", kind, Duration.ofSeconds(30)).isEmpty());
        assertEquals("DONE", queue.inspect(run.id()).orElseThrow().asString("state"));
    }

    @Test
    void nonObjectRunPayloadIsRejectedRatherThanClaimedAsEmptyInput() {
        String kind = "test.queue.corrupt." + System.nanoTime();
        var run = runs.create(kind, "queue-test-corrupt-" + System.nanoTime(), "corrupt");
        queue.enqueue(new RunJobDispatch.Job(run.id(), kind, "acct", Map.of("code", "600519")));
        db.db().execute("UPDATE cloud_run_job SET payload = ? WHERE run_id = ?", "[]", run.id().value());

        var error = assertThrows(IllegalStateException.class,
            () -> queue.claim("worker-corrupt", kind, Duration.ofSeconds(10)));
        assertTrue(error.getMessage().contains("空输入 run"), error.getMessage());
        db.db().execute("DELETE FROM cloud_run_job WHERE run_id = ?", run.id().value());
    }

    /**
     * 租约过期后（即使尚未被重领）旧 worker 不能再续约、完成或重排：
     * 否则失租窗口里旧结果会覆盖即将接管的队列状态。
     */
    @Test
    void expiredLeaseCannotHeartbeatCompleteOrRetry() {
        String kind = "test.queue.expired." + System.nanoTime();
        var run = runs.create(kind, "queue-expired-" + System.nanoTime(), "expired");
        assertTrue(queue.enqueue(new RunJobDispatch.Job(run.id(), kind,
            "acct", Map.of("code", "600519", "market", "CN"))));
        var claimed = queue.claim("worker-a", kind, Duration.ofSeconds(30)).orElseThrow();
        var lease = new RunLease("worker-a", claimed.attempts());
        db.db().execute("UPDATE cloud_run_job SET lease_until = ? WHERE run_id = ?",
            System.currentTimeMillis() - 1_000, run.id().value());

        assertFalse(queue.heartbeat(run.id(), lease, Duration.ofSeconds(30)));
        assertFalse(queue.complete(run.id(), lease));
        assertFalse(queue.fail(run.id(), lease, "late"));
        assertFalse(queue.retry(run.id(), lease, Duration.ZERO, "late"));
        assertEquals("LEASED", queue.inspect(run.id()).orElseThrow().asString("state"));
        assertTrue(queue.claim("worker-b", kind, Duration.ofSeconds(30)).isPresent(),
            "过期租约应可被新 Worker 接管");
    }

    @Test
    void retryReturnsJobToPendingAndIncrementsAttempts() {
        String kind = "test.queue." + System.nanoTime();
        var run = runs.create(kind, "queue-test-" + System.nanoTime(), "retry");
        assertTrue(queue.enqueue(new RunJobDispatch.Job(run.id(), kind,
            "acct", Map.of("code", "000001", "market", "CN"))));

        var first = queue.claim("worker-a", kind, Duration.ofSeconds(30))
            .orElseThrow();
        assertEquals(1, first.attempts());
        assertTrue(queue.retry(run.id(), new RunLease("worker-a", first.attempts()),
            Duration.ZERO, "temporary failure"));

        var second = queue.claim("worker-b", kind, Duration.ofSeconds(30))
            .orElseThrow();
        assertEquals(2, second.attempts());
        assertTrue(queue.fail(run.id(), new RunLease("worker-b", second.attempts()), "boom"));
        assertEquals("FAILED", queue.inspect(run.id()).orElseThrow().asString("state"));
    }

    /** 同 worker 重领后 attempt 递增：旧 attempt 的续约/终态/重试都必须失效。 */
    @Test
    void staleAttemptCannotTouchQueueAfterSameWorkerReclaims() {
        String kind = "test.queue.fence." + System.nanoTime();
        var run = runs.create(kind, "queue-fence-" + System.nanoTime(), "fence");
        assertTrue(queue.enqueue(new RunJobDispatch.Job(run.id(), kind,
            "acct", Map.of("code", "600519", "market", "CN"))));
        var first = queue.claim("worker-a", kind, Duration.ofSeconds(30)).orElseThrow();
        assertEquals(1, first.attempts());
        db.db().execute("UPDATE cloud_run_job SET lease_until = ? WHERE run_id = ?",
            System.currentTimeMillis() - 1_000, run.id().value());
        var second = queue.claim("worker-a", kind, Duration.ofSeconds(30)).orElseThrow();
        assertEquals(2, second.attempts(), "同 worker 重领也必须递增 attempt");

        var oldLease = new RunLease("worker-a", first.attempts());
        var newLease = new RunLease("worker-a", second.attempts());
        assertFalse(queue.heartbeat(run.id(), oldLease, Duration.ofSeconds(30)));
        assertFalse(queue.complete(run.id(), oldLease));
        assertFalse(queue.fail(run.id(), oldLease, "old"));
        assertFalse(queue.retry(run.id(), oldLease, Duration.ZERO, "old"));
        assertFalse(queue.heartbeat(run.id(), new RunLease("worker-b", second.attempts()),
            Duration.ofSeconds(30)), "owner 不匹配不得续约");

        var leased = queue.inspect(run.id()).orElseThrow();
        assertEquals("LEASED", leased.asString("state"));
        assertEquals("worker-a", leased.asString("lease_owner"));
        assertEquals(2, leased.asInt("attempts"));
        assertTrue(leased.asLong("lease_until") > System.currentTimeMillis(),
            "旧 attempt 不得破坏新租约");

        assertTrue(queue.heartbeat(run.id(), newLease, Duration.ofSeconds(30)));
        assertTrue(queue.complete(run.id(), newLease));
        assertEquals("DONE", queue.inspect(run.id()).orElseThrow().asString("state"));
    }
}
