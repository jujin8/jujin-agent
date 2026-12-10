package com.jujin.agent.abilities.diagnosis;

import com.jujin.agent.assess.run.DiagnosisRunService;

import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.assess.engine.DiagnosisPort;
import com.jujin.agent.runtime.run.RunHandle;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 提交即返回、终态带原因 —— 这两条是这次形态改动的全部价值所在。
 *
 * <p>用真的 `FileRunStore`（同一个实现、同一个文件布局），只把 DAG 换成假端口：
 * 要验的是"run 的形态对不对"，不是"图跑得对不对"。
 */
class DiagnosisRunServiceTest {

    private static com.jujin.agent.local.storage.db.FileRunStore runs(Path home) {
        return new com.jujin.agent.local.storage.db.FileRunStore(home, java.time.Clock.systemUTC());
    }

    private static DiagnosisRunService service(DiagnosisPort port, Path home) {
        return new DiagnosisRunService(port, runs(home), new com.jujin.agent.runtime.run.RunCancellations());
    }

    private static RunHandle await(java.util.function.Supplier<RunHandle> get, Predicate<RunHandle> until)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            var h = get.get();
            if (until.test(h)) return h;
            Thread.sleep(10);
        }
        fail("等待 run 到达预期状态超时");
        return null;
    }

    private static DiagnosisResult sample() {
        return new DiagnosisResult("600519", "贵州茅台", "2026-11-11",
            DiagnosisResult.Decision.BUY, BigDecimal.valueOf(82), "估值合理，维持买入",
            List.of(), "辩论摘要", "计划", "交易方案", "风险摘要",
            BigDecimal.valueOf(30), "回调超 15%", "跌破成本 20% 止损", "分三批建仓", null, "[]", false, "");
    }

    // ── 提交即返回 ──────────────────────────────────────────

    /** 核心断言：DAG 还在跑的时候，submit 已经返回了。 */
    @Test
    void submitReturnsBeforeDiagnosisFinishes(@TempDir Path home) throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        DiagnosisPort slow = new FakePort(null, () -> {
            started.countDown();
            awaitLatch(release);
        });

        var store = runs(home);
        var service = new DiagnosisRunService(slow, store, new com.jujin.agent.runtime.run.RunCancellations());
        var handle = service.submit("local", "600519", Market.CN, null);

        assertTrue(started.await(2, TimeUnit.SECONDS), "执行应已开始");
        assertEquals(RunStatus.QUEUED, handle.status(), "提交返回的是 RUNNING 之前的快照");
        // 放行并**等它真的结束**：否则临时目录会在后台线程还在写盘时被删掉
        // （@TempDir 的清理竞态，本仓库在 ApprovalExpiryTest 上踩过一次）
        release.countDown();
        await(() -> store.get(handle.id()).orElseThrow(), RunHandle::terminal);
    }

    /** 成功路径：SUCCEEDED + 摘要里带决策。 */
    @Test
    void successRun_endsSucceededWithSummary(@TempDir Path home) throws Exception {
        var store = runs(home);
        var service = new DiagnosisRunService(new FakePort(sample(), null), store, new com.jujin.agent.runtime.run.RunCancellations());
        var id = service.submit("local", "600519", Market.CN, null).id();

        var done = await(() -> store.get(id).orElseThrow(), RunHandle::terminal);

        assertEquals(RunStatus.SUCCEEDED, done.status());
        assertTrue(done.summary().contains("决策：BUY"), done.summary());
        assertNotNull(done.finishedAt());
    }

    /** 异常 → FAILED 且带原因（不能返回"看起来正常"的空结论）。 */
    @Test
    void failureEndsFailedWithReason(@TempDir Path home) throws Exception {
        var store = runs(home);
        DiagnosisPort boom = new FakePort(null, () -> { throw new IllegalStateException("LLM 超时"); });
        var id = new DiagnosisRunService(boom, store, new com.jujin.agent.runtime.run.RunCancellations()).submit("local", "600519", Market.CN, null).id();

        var done = await(() -> store.get(id).orElseThrow(), RunHandle::terminal);

        assertEquals(RunStatus.FAILED, done.status());
        assertTrue(done.error().contains("LLM 超时"), done.error());
    }

    /** 跑了但没结论：也是 FAILED，且要说清"不算作没有风险"。 */
    @Test
    void nullResult_isFailedNotSilentSuccess(@TempDir Path home) throws Exception {
        var store = runs(home);
        var id = new DiagnosisRunService(new FakePort(null, null), store, new com.jujin.agent.runtime.run.RunCancellations())
            .submit("local", "600519", Market.CN, null).id();

        var done = await(() -> store.get(id).orElseThrow(), RunHandle::terminal);

        assertEquals(RunStatus.FAILED, done.status());
        assertTrue(done.error().contains("没有风险"), done.error());
    }

    /** agent 运行器未装配时必须明确拒绝，不能落一个永远跑不动的 run。 */
    @Test
    void agentSubmissionWithoutRunnerFailsExplicitly(@TempDir Path home) {
        var store = runs(home);
        var service = new DiagnosisRunService(new FakePort(sample(), null), store,
            new com.jujin.agent.runtime.run.RunCancellations());
        assertThrows(IllegalStateException.class,
            () -> service.submitAgent("local", "600519", Market.CN, null, null));
        assertTrue(store.nonTerminal().isEmpty(), "未装配时不应留下 run");
    }

    @Test
    void runCarriesKindAndAccount(@TempDir Path home) throws Exception {
        var store = runs(home);
        var h = new DiagnosisRunService(new FakePort(sample(), null), store, new com.jujin.agent.runtime.run.RunCancellations())
            .submit("acc-1", "600519", Market.CN, null);

        assertEquals(DiagnosisRunService.KIND, h.kind());
        assertEquals("acc-1", h.accountId());
        assertTrue(h.title().contains("600519"), h.title());
        await(() -> store.get(h.id()).orElseThrow(), RunHandle::terminal);
    }

    /** **取消即结果作废**：执行体跑完也不许把 CANCELLED 覆盖成 SUCCEEDED。 */
    @Test
    void cancelDuringRun_discardsResult(@TempDir Path home) throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var store = runs(home);
        var service = new DiagnosisRunService(new FakePort(sample(), () -> {
            started.countDown();
            awaitLatch(release);
        }), store, new com.jujin.agent.runtime.run.RunCancellations());
        var id = service.submit("local", "600519", Market.CN, null).id();
        assertTrue(started.await(2, TimeUnit.SECONDS), "执行应已开始");

        assertTrue(service.cancel(id, "local", "用户点了停止"));
        assertEquals(RunStatus.CANCELLED, store.get(id).orElseThrow().status());

        release.countDown();       // 执行体跑完，但结果必须被丢弃
        // 等它收尾（避免 @TempDir 清理竞态），并确认状态没被覆盖
        Thread.sleep(200);
        assertEquals(RunStatus.CANCELLED, store.get(id).orElseThrow().status(),
            "取消后不许出现 SUCCEEDED 覆盖");
        assertNull(store.get(id).orElseThrow().summary(), "被取消的 run 不该有结论摘要");
    }

    @Test
    void fullResultIsStoredAndPaged(@TempDir Path home) throws Exception {
        var objects = new com.jujin.agent.local.storage.object.FileObjectStorage(home);
        var store = runs(home);
        var result = new DiagnosisResult("600519", "贵州茅台", "2026-11-11",
            DiagnosisResult.Decision.BUY, BigDecimal.valueOf(82), "估值合理，维持买入",
            List.of(new DiagnosisResult.AnalystReport("analyst_technical",
                "技术面长文 ".repeat(900), "bullish", 80)),
            "辩论摘要", "计划", "交易方案", "风险摘要",
            BigDecimal.valueOf(30), "回调超 15%", "跌破成本 20% 止损", "分三批建仓", null, "[]", false, "");
        var service = new DiagnosisRunService(new FakePort(result, null), store,
            new com.jujin.agent.runtime.run.RunCancellations(), objects);
        var id = service.submit("local", "600519", Market.CN, null).id();
        await(() -> store.get(id).orElseThrow(), RunHandle::terminal);

        var stored = objects.get(DiagnosisRunService.RESULT_BUCKET,
            DiagnosisRunService.resultKey("local", id));
        assertTrue(stored.isPresent(), "完整正文必须写入对象存储");
        String full = new String(stored.get(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(full.length() > 4_000, "测试样本应超过一页");
        assertTrue(full.contains("## 分析师报告"), full.substring(0, Math.min(200, full.length())));

        var first = service.resultPage(id, "local", 0, 4_000);
        assertTrue(first.contains("runId: " + id.value()), first);
        assertTrue(first.contains("nextOffset: 4000"), first);
        assertTrue(first.contains("不要一次取全文"), first);

        var second = service.resultPage(id, "local", 4_000, 4_000);
        assertTrue(second.contains("全文: " + full.length()), second);
        assertFalse(first.equals(second));
    }


    /** durable queue 生效时，submit 不应该再启动本地虚拟线程；payload 必须可重建执行。 */
    @Test
    void durableDispatchReturnsQueuedRunAndExecuteQueuedRunsIt(@TempDir Path home) throws Exception {
        var store = runs(home);
        var captured = new java.util.concurrent.atomic.AtomicReference<RunJobDispatch.Job>();
        var executed = new java.util.concurrent.atomic.AtomicInteger();
        RunJobDispatch dispatch = job -> {
            captured.set(job);
            return true;
        };
        var service = new DiagnosisRunService(new FakePort(sample(), executed::incrementAndGet),
            store, new com.jujin.agent.runtime.run.RunCancellations(), null, dispatch);

        var handle = service.submit("acc-queue", "600519", Market.CN, "value");
        assertEquals(RunStatus.QUEUED, handle.status());
        assertEquals(0, executed.get(), "durable enqueue 后不能启动本地执行线程");
        var job = captured.get();
        assertNotNull(job);
        assertEquals(handle.id(), job.runId());
        assertEquals("600519", job.payload().get("code"));
        assertEquals("CN", job.payload().get("market"));
        assertEquals("value", job.payload().get("style"));

        service.executeQueued(job.runId(), job.accountId(), "600519", Market.CN, "value");
        var done = await(() -> store.get(handle.id()).orElseThrow(), RunHandle::terminal);
        assertEquals(RunStatus.SUCCEEDED, done.status());
        assertEquals(1, executed.get());
    }

    /** 跨账户：B 拿到 A 的 runId 也不能读状态/全文/取消。 */
    @Test
    void runIdIsScopedByAccount(@TempDir Path home) throws Exception {
        var objects = new com.jujin.agent.local.storage.object.FileObjectStorage(home);
        var store = runs(home);
        var service = new DiagnosisRunService(new FakePort(sample(), null), store,
            new com.jujin.agent.runtime.run.RunCancellations(), objects);
        var id = service.submit("acc-a", "600519", Market.CN, null).id();
        await(() -> store.get(id).orElseThrow(), RunHandle::terminal);

        assertFalse(service.cancel(id, "acc-b", "不允许"), "B 不能取消 A 的 run");
        assertTrue(service.resultPage(id, "acc-b", 0, 4_000).contains("没有这个 run"),
            "B 不能读到 A 的完整结果");
        assertTrue(service.resultPage(id, "acc-a", 0, 4_000).contains("runId: " + id.value()),
            "A 自己仍可读取");
    }

    // ── 假端口 ──────────────────────────────────────────────

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 只实现 full：light 在本次改动里不走 run，留 UnsupportedOperationException 反而能发现误用。 */
    private record FakePort(DiagnosisResult result, Runnable body) implements DiagnosisPort {
        @Override public DiagnosisResult light(String accountId, String code, Market market,
                                               String style, com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
            throw new UnsupportedOperationException("run 只走 full");
        }

        @Override public DiagnosisResult full(String accountId, String code, Market market,
                                              String style, com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
            if (body != null) body.run();
            return result;
        }
    }
}
