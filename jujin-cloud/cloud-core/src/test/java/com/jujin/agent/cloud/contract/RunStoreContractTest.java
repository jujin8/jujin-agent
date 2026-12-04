package com.jujin.agent.cloud.contract;

import com.jujin.agent.runtime.run.RunHandle;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.runtime.run.RunStore;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link RunStore} 的端口契约 —— **同一组行为分别跑 local 文件与 Postgres**。
 *
 * <p>为什么需要：两个实现各自有测试，但“同一操作在两边语义一致”没人钉。
 * 例如取消是否只生效一次、终态能否被改写、启动清理是否只处理非终态 ——
 * 这些差异不会让任何单边测试变红，却会让“换存储”变成行为变化。
 */
abstract class RunStoreContractTest {

    protected abstract RunStore store();

    private static String account() {
        return "contract-run-" + System.nanoTime();
    }

    private RunHandle create(String account) {
        return store().create("contract.run", account, "契约测试");
    }

    @Test
    void createIsQueuedAndReadable() {
        var h = create(account());
        assertEquals(RunStatus.QUEUED, h.status());
        var read = store().get(h.id()).orElseThrow();
        assertEquals(RunStatus.QUEUED, read.status());
        assertEquals("契约测试", read.title());
        assertEquals("contract.run", read.kind());
    }

    @Test
    void markRunningProgressAndSucceed() {
        var h = create(account());
        store().markRunning(h.id());
        store().progress(h.id(), "step-2", 2);

        var running = store().get(h.id()).orElseThrow();
        assertEquals(RunStatus.RUNNING, running.status());
        assertEquals("step-2", running.currentStep());
        assertEquals(2, running.stepsDone());

        store().finish(h.id(), RunStatus.SUCCEEDED, "ok", null);
        var done = store().get(h.id()).orElseThrow();
        assertEquals(RunStatus.SUCCEEDED, done.status());
        assertTrue(done.terminal());
    }

    @Test
    void cancelOnlyWorksOnce() {
        var h = create(account());
        store().markRunning(h.id());

        assertTrue(store().cancel(h.id(), "取消"));
        assertEquals(RunStatus.CANCELLED, store().get(h.id()).orElseThrow().status());
        assertFalse(store().cancel(h.id(), "再取消"), "终态不能被重复取消");
        assertFalse(store().cancel(com.jujin.agent.runtime.run.RunId.of("missing-run"), "x"));
    }

    @Test
    void terminalCannotMoveAgain() {
        var h = create(account());
        store().markRunning(h.id());
        store().finish(h.id(), RunStatus.SUCCEEDED, "ok", null);

        assertThrows(IllegalStateException.class,
            () -> store().finish(h.id(), RunStatus.FAILED, null, "late failure"));
        assertEquals(RunStatus.SUCCEEDED, store().get(h.id()).orElseThrow().status());
    }

    @Test
    void failedRequiresAReason() {
        var h = create(account());
        store().markRunning(h.id());
        assertThrows(IllegalArgumentException.class,
            () -> store().finish(h.id(), RunStatus.FAILED, null, null));
    }

    @Test
    void interruptLeftoversMarksNonTerminalRuns() {
        var h = create(account());
        store().markRunning(h.id());

        store().interruptLeftovers("契约测试清理");

        assertEquals(RunStatus.INTERRUPTED, store().get(h.id()).orElseThrow().status());
    }

    @Test
    void recentIsAccountScoped() {
        String a = account();
        String b = account();
        var runA = create(a);
        create(b);

        List<RunHandle> recent = store().recent(a, 10);
        assertTrue(recent.stream().anyMatch(x -> x.id().equals(runA.id())));
        assertTrue(recent.stream().allMatch(x -> a.equals(x.accountId())),
            "recent 不能返回其他账户的 run: " + recent);
    }
}
