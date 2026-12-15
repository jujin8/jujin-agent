package com.jujin.agent.cloud.runner;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.job.PostgresRunJobQueue;
import com.jujin.agent.cloud.store.job.PostgresRunStore;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** 心跳失租：中断执行线程、不写共享终态、消费循环继续存活（审计 P1-c2）。 */
class CloudJobRunnerLeaseTest {

    private CloudDatabase db;
    private PostgresRunStore runs;
    private PostgresRunJobQueue queue;
    private CloudJobRunner runner;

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
        if (runner != null) runner.close();
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void leaseLostInterruptsHandlerSkipsFinishAndLoopContinues() throws Exception {
        var kind = "test.lease." + System.nanoTime();
        var started = new CountDownLatch(1);
        var lost = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var failCalled = new AtomicBoolean(false);
        var seen = new CopyOnWriteArrayList<String>();
        var first = runs.create(kind, "acct-lease", "first");
        var second = runs.create(kind, "acct-lease", "second");

        CloudJobHandler handler = new CloudJobHandler() {
            @Override public String kind() { return kind; }

            @Override public void execute(RunJobDispatch.Job job, int attempt) throws Exception {
                seen.add(job.runId().value());
                if (job.runId().equals(first.id())) {
                    started.countDown();
                    try {
                        new CountDownLatch(1).await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        interrupted.countDown();
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }

            @Override public boolean terminal(RunJobDispatch.Job job) {
                return job.runId().equals(second.id());
            }

            @Override public void fail(RunJobDispatch.Job job, String reason) {
                failCalled.set(true);
            }

            @Override public void onLeaseLost(RunJobDispatch.Job job) {
                if (job.runId().equals(first.id())) lost.countDown();
            }
        };
        runner = new CloudJobRunner(queue, List.of(handler),
            Duration.ofSeconds(2), Duration.ofMillis(50));
        runner.start();

        assertTrue(queue.enqueue(new RunJobDispatch.Job(first.id(), kind, "acct-lease", Map.of())));
        assertTrue(started.await(5, TimeUnit.SECONDS), "handler 应开始执行");

        // 模拟被另一副本接管：lease_owner 变成别的 worker → 下一次心跳返回 false。
        db.db().execute("UPDATE cloud_run_job SET lease_owner='other-worker', lease_until=?, "
                + "updated_at=? WHERE run_id=?",
            System.currentTimeMillis() + 120_000, System.currentTimeMillis(), first.id().value());

        assertTrue(lost.await(5, TimeUnit.SECONDS), "失租必须回调 onLeaseLost");
        assertTrue(interrupted.await(5, TimeUnit.SECONDS), "失租必须中断执行线程");
        Thread.sleep(200);   // 给旧 worker 留出（不该发生的）finish 写入时间

        var row = queue.inspect(first.id()).orElseThrow();
        assertEquals("LEASED", row.asString("state"), "失租后不得被旧 worker 改成 DONE/FAILED/RETRY");
        assertEquals("other-worker", row.asString("lease_owner"));
        assertEquals(1, row.asInt("attempts"));
        assertFalse(failCalled.get(), "失租后不得调用 handler.fail");

        // 消费循环仍存活：能领取并完成下一条 job。
        assertTrue(queue.enqueue(new RunJobDispatch.Job(second.id(), kind, "acct-lease", Map.of())));
        var deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            var state = queue.inspect(second.id()).orElseThrow().asString("state");
            if ("DONE".equals(state)) break;
            Thread.sleep(25);
        }
        assertEquals("DONE", queue.inspect(second.id()).orElseThrow().asString("state"),
            "失租后消费循环必须继续处理下一条 job；已执行=" + seen);
    }

    /** handler 忽略 interrupt：失租后旧 worker 不得被它卡死，消费循环继续处理下一条。 */
    @Test
    void handlerIgnoringInterruptDoesNotBlockLoopAfterLeaseLost() throws Exception {
        var kind = "test.lease.stuck." + System.nanoTime();
        var started = new CountDownLatch(1);
        var releaseStuck = new CountDownLatch(1);
        var seen = new CopyOnWriteArrayList<String>();
        var first = runs.create(kind, "acct-stuck", "first");
        var second = runs.create(kind, "acct-stuck", "second");

        CloudJobHandler handler = new CloudJobHandler() {
            @Override public String kind() { return kind; }

            @Override public void execute(RunJobDispatch.Job job, int attempt) throws Exception {
                seen.add(job.runId().value());
                if (job.runId().equals(first.id())) {
                    started.countDown();
                    while (true) {
                        try {
                            if (releaseStuck.await(30, TimeUnit.SECONDS)) return;
                        } catch (InterruptedException ignored) {
                            // 故意忽略中断，模拟不配合的 handler。
                        }
                    }
                }
            }

            @Override public boolean terminal(RunJobDispatch.Job job) {
                return job.runId().equals(second.id());
            }
        };
        runner = new CloudJobRunner(queue, List.of(handler),
            Duration.ofSeconds(2), Duration.ofMillis(50));
        runner.start();
        try {
            assertTrue(queue.enqueue(new RunJobDispatch.Job(first.id(), kind, "acct-stuck", Map.of())));
            assertTrue(started.await(5, TimeUnit.SECONDS), "handler 应开始执行");
            db.db().execute("UPDATE cloud_run_job SET lease_owner='other-worker', lease_until=?, "
                    + "updated_at=? WHERE run_id=?",
                System.currentTimeMillis() + 120_000, System.currentTimeMillis(), first.id().value());

            Thread.sleep(300); // 等心跳观测失租并 interrupt 执行线程
            assertTrue(queue.enqueue(new RunJobDispatch.Job(second.id(), kind, "acct-stuck", Map.of())));
            var deadline = System.currentTimeMillis() + 6_000;
            while (System.currentTimeMillis() < deadline) {
                var state = queue.inspect(second.id()).orElseThrow().asString("state");
                if ("DONE".equals(state)) break;
                Thread.sleep(25);
            }
            assertEquals("DONE", queue.inspect(second.id()).orElseThrow().asString("state"),
                "handler 忽略中断时消费循环仍必须继续处理下一条 job；已执行=" + seen);
            assertEquals("LEASED", queue.inspect(first.id()).orElseThrow().asString("state"),
                "失租的 job 不得被旧 worker 改成 DONE/FAILED/RETRY");
        } finally {
            releaseStuck.countDown();
        }
    }
}
