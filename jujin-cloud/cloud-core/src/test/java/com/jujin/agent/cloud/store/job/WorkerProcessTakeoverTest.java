package com.jujin.agent.cloud.store.job;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.cloud.config.CloudPostgresConfig;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 独立 JVM 的 Worker 崩溃接管：worker-a 领取后直接 halt，worker-b 在租约过期后接管。
 *
 * <p>与 {@link WorkerLeaseTakeoverTest}（同 JVM 多连接模拟）互补，这里验证真实的
 * 进程崩溃（连接池未关闭、未发 heartbeat）后的接管路径。
 */
class WorkerProcessTakeoverTest {

    private static final long LEASE_SECONDS = 2;
    private static final long WORKER_TIMEOUT_SECONDS = 60;

    private CloudDatabase owner;
    private String kind;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        owner = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        kind = "test.process.takeover." + System.nanoTime();
    }

    @AfterEach
    void tearDown() {
        if (owner != null) {
            owner.db().execute("DELETE FROM cloud_run_job WHERE kind = ?", kind);
            owner.db().execute("DELETE FROM cloud_run WHERE kind = ?", kind);
            owner.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void crashedWorkerLeaseIsTakenOverByAnotherProcess() throws Exception {
        RunStore runs = new PostgresRunStore(owner);
        var run = runs.create(kind, "takeover-process", "cross-process worker takeover");
        var queue = new PostgresRunJobQueue(owner);
        assertTrue(queue.enqueue(new RunJobDispatch.Job(run.id(), kind,
            "takeover-process", Map.of("code", "600519"))));

        // Worker A：独立 JVM 领取后 halt(0)，模拟进程崩溃（不 heartbeat、不关连接）。
        var a = runWorker("claim-a", run.id().value(), LEASE_SECONDS);
        assertEquals(0, a.exitCode(), "worker A 应正常 halt: " + a.output);
        assertTrue(a.output.contains("CLAIMED worker=worker-a attempts=1"), a.output);

        var leased = queue.inspect(run.id()).orElseThrow();
        assertEquals("LEASED", leased.asString("state"), "崩溃后应留下过期租约");
        assertEquals("worker-a", leased.asString("lease_owner"));

        // 租约过期后再启动 Worker B（真实跨进程接管）。
        Thread.sleep(LEASE_SECONDS * 1_000 + 1_500);

        var b = runWorker("claim-b", run.id().value(), 30);
        assertEquals(0, b.exitCode(), "worker B 应成功接管: " + b.output);
        assertTrue(b.output.contains("CLAIMED worker=worker-b attempts=2"), b.output);
        assertTrue(b.output.contains("COMPLETED worker=worker-b"), b.output);

        var done = queue.inspect(run.id()).orElseThrow();
        assertEquals("DONE", done.asString("state"));
        assertEquals(2, done.asInt("attempts"));
        assertNull(done.asString("lease_owner"));
    }

    private ProcessResult runWorker(String action, String runId, long leaseSeconds)
            throws IOException, InterruptedException {
        String classpath = System.getProperty("surefire.test.class.path");
        if (classpath == null || classpath.isBlank()) {
            classpath = System.getProperty("java.class.path");
        }
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String url = System.getProperty(CloudPostgresConfig.URL, "");
        assertFalse(url.isBlank(), "需要 PostgreSQL 测试连接（JJ_TEST_POSTGRES_URL）");
        List<String> command = new ArrayList<>(List.of(
            java, "-cp", classpath,
            WorkerProcessMain.class.getName(),
            action, kind, runId, String.valueOf(leaseSeconds), url,
            System.getProperty(CloudPostgresConfig.USERNAME, ""),
            System.getProperty(CloudPostgresConfig.PASSWORD, "")));

        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output;
        try {
            if (!process.waitFor(WORKER_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                fail("worker 子进程超时（" + WORKER_TIMEOUT_SECONDS + "s）：" + action);
            }
            output = new String(process.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8).strip();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        return new ProcessResult(process.exitValue(), output);
    }

    private record ProcessResult(int exitCode, String output) {}
}
