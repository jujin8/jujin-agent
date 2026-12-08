package com.jujin.agent.cloud.store;

import com.jujin.agent.cloud.store.job.PostgresRunJobQueue;

import com.jujin.agent.cloud.store.job.PostgresRunStore;

import com.jujin.agent.assess.run.DiagnosisRunService;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.assess.engine.DiagnosisPort;
import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.cloud.runner.CloudJobRunner;
import com.jujin.agent.cloud.runner.DiagnosisCloudJobHandler;
import com.jujin.agent.runtime.run.RunCancellations;
import com.jujin.agent.runtime.run.RunHandle;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** durable queue + Cloud Runner 的真实 PostgreSQL 端到端路径。 */
class CloudJobRunnerTest {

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
        // 其它配置测试可能留下未消费的 diagnosis job；Worker 测试只消费自己刚造的那条。
        db.db().execute("DELETE FROM cloud_run_job WHERE kind = ?", DiagnosisRunService.KIND);
    }

    @AfterEach
    void tearDown() {
        if (runner != null) runner.close();
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void runnerClaimsQueuedRunAndWritesSucceededTerminalState() throws Exception {
        var run = runs.create(DiagnosisRunService.KIND, "worker-queue-" + System.nanoTime(), "worker");
        var service = new DiagnosisRunService(new FakePort(), runs, new RunCancellations(),
            null, RunJobDispatch.INLINE);
        runner = new CloudJobRunner(queue,
            List.of(new DiagnosisCloudJobHandler(service, runs)));
        runner.start();

        assertTrue(queue.enqueue(new RunJobDispatch.Job(run.id(), DiagnosisRunService.KIND,
            run.accountId(), Map.of("code", "600519", "market", "CN"))));
        var done = await(() -> runs.get(run.id()).orElseThrow(), RunHandle::terminal);

        assertEquals(RunStatus.SUCCEEDED, done.status());
        // Worker 先写领域终态，再 complete durable queue；两个状态之间有一个很短的窗口。
        assertEquals("DONE", awaitQueueState(run.id(), "DONE"));
    }

    private String awaitQueueState(com.jujin.agent.runtime.run.RunId id, String expected)
            throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            var state = queue.inspect(id).orElseThrow().asString("state");
            if (expected.equals(state)) return state;
            Thread.sleep(25);
        }
        fail("等待 queue 状态超时: " + expected);
        return null;
    }

    private static RunHandle await(java.util.function.Supplier<RunHandle> get,
                                   java.util.function.Predicate<RunHandle> until) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            var h = get.get();
            if (until.test(h)) return h;
            Thread.sleep(25);
        }
        fail("等待 runner 完成超时");
        return null;
    }

    private static final class FakePort implements DiagnosisPort {
        @Override public DiagnosisResult light(String accountId, String code, Market market,
                                               String style, com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
            throw new UnsupportedOperationException("runner 只走 full");
        }

        @Override public DiagnosisResult full(String accountId, String code, Market market,
                                              String style, com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
            return new DiagnosisResult("600519", "贵州茅台", "2026-11-11",
                DiagnosisResult.Decision.BUY, BigDecimal.valueOf(82), "估值合理，维持买入",
                List.of(), "辩论摘要", "计划", "交易方案", "风险摘要",
                BigDecimal.valueOf(30), "回调超 15%", "跌破成本 20% 止损", "分三批建仓", null, "[]", false, "");
        }
    }
}
