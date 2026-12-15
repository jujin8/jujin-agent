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

/** 模拟 Worker A 领取任务后崩溃，Worker B 在 lease 过期后接管。 */
class WorkerLeaseTakeoverTest {

    private CloudDatabase owner;
    private CloudDatabase workerA;
    private CloudDatabase workerB;
    private PostgresRunJobQueue queueA;
    private PostgresRunJobQueue queueB;
    private String kind;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        owner = db();
        workerA = db();
        workerB = db();
        queueA = new PostgresRunJobQueue(workerA);
        queueB = new PostgresRunJobQueue(workerB);
        kind = "test.takeover." + System.nanoTime();
    }

    @AfterEach
    void tearDown() {
        if (owner != null) {
            owner.db().execute("DELETE FROM cloud_run_job WHERE kind = ?", kind);
            owner.db().execute("DELETE FROM cloud_run WHERE kind = ?", kind);
            owner.close();
        }
        if (workerA != null) workerA.close();
        if (workerB != null) workerB.close();
        PostgresTestSupport.clear();
    }

    @Test
    void expiredLeaseCanBeTakenOverByAnotherWorker() throws Exception {
        RunStore runs = new PostgresRunStore(owner);
        var run = runs.create(kind, "takeover", "worker takeover");
        assertTrue(queueA.enqueue(new RunJobDispatch.Job(run.id(), kind,
            "takeover", Map.of("code", "600519"))));
        var firstClaim = queueA.claim("worker-a", kind, Duration.ofSeconds(1)).orElseThrow();
        assertEquals(1, firstClaim.attempts());
        assertTrue(queueB.claim("worker-b", kind, Duration.ofSeconds(1)).isEmpty(),
            "lease 未过期时不能抢");

        Thread.sleep(1_250);
        var takeover = queueB.claim("worker-b", kind, Duration.ofSeconds(30)).orElseThrow();
        assertEquals(2, takeover.attempts());
        assertEquals(run.id(), takeover.job().runId());
        var lease = new RunLease("worker-b", takeover.attempts());
        assertTrue(queueB.heartbeat(run.id(), lease, Duration.ofSeconds(30)));
        assertTrue(queueB.complete(run.id(), lease));
        assertEquals("DONE", queueB.inspect(run.id()).orElseThrow().asString("state"));
    }

    private static CloudDatabase db() {
        return new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
    }
}
