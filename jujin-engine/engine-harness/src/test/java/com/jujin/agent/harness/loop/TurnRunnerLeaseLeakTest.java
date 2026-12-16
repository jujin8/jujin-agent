package com.jujin.agent.harness.loop;

import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.agent.storage.AccountContext;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 会话闸泄漏回归（审计 P1-e2）：tryStart 成功后、进入执行 try 前的准备步骤若抛异常，
 * 也必须释放租约；否则 local 内存租约没有 TTL，该会话会永久 BUSY。
 */
class TurnRunnerLeaseLeakTest {

    private static final String ACC = AccountContext.LOCAL_ID;
    private static final String SID = "s-lease-leak";
    private static final SessionKey KEY = SessionKey.of(ACC, SID);

    private static TurnRunner runner(SessionStorePort store, TurnLeaseStore leases) {
        return new TurnRunner(store, new SessionHub(store), true,
            TurnRunner.DEFAULT_HISTORY_MAX_CHARS, null,
            TurnRunner.DEFAULT_DIGEST_MIN_NEW_CHARS, TurnRunner.STALL_MS, leases);
    }

    /** store 方法首次调用抛异常；之后正常委托，方便验证第二次 run 能跑。 */
    private static SessionStorePort failingStore(SessionStorePort delegate, String method,
                                                 Supplier<Throwable> failure) {
        var remaining = new AtomicInteger(1);
        return (SessionStorePort) Proxy.newProxyInstance(
            TurnRunnerLeaseLeakTest.class.getClassLoader(),
            new Class<?>[]{SessionStorePort.class},
            (proxy, invoked, args) -> {
                if (method.equals(invoked.getName()) && remaining.getAndDecrement() > 0) {
                    throw failure.get();
                }
                try {
                    return invoked.invoke(delegate, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
    }

    @Test
    void visibleHistoryFailureReleasesLeaseAndNextTurnRuns() {
        var real = new SessionStore(new InMemorySessionRepository());
        var store = failingStore(real, "visibleEvents",
            () -> new IllegalStateException("模拟事件读取失败"));
        var leases = new InMemoryTurnLeaseStore();
        try (var turns = runner(store, leases)) {
            assertThrows(IllegalStateException.class,
                () -> turns.run(ACC, SID, ctx -> "never", null));

            assertFalse(leases.isRunning(KEY), "准备阶段失败必须释放会话闸");
            var second = turns.run(ACC, SID, ctx -> "ok", null);
            assertTrue(second.ok(), second.error());
            assertFalse(leases.isRunning(KEY), "正常结束后同样释放");
        }
    }

    @Test
    void beginTurnFailureReleasesLease() {
        var real = new SessionStore(new InMemorySessionRepository());
        var store = failingStore(real, "appendNext",
            () -> new AssertionError("模拟 beginTurn 写状态失败"));
        var leases = new InMemoryTurnLeaseStore();
        try (var turns = runner(store, leases)) {
            assertThrows(AssertionError.class,
                () -> turns.run(ACC, SID, ctx -> "never", null));

            assertFalse(leases.isRunning(KEY), "beginTurn 失败也必须释放会话闸");
            var second = turns.run(ACC, SID, ctx -> "ok", null);
            assertTrue(second.ok(), second.error());
        }
    }

    /** 准备阶段（读历史/摘要）收到的停止请求不能被后面的 clearCancel 抹掉。 */
    @Test
    void cancelRequestedDuringPreparationIsNotLost() {
        var real = new SessionStore(new InMemorySessionRepository());
        var runnerRef = new java.util.concurrent.atomic.AtomicReference<TurnRunner>();
        var firstRead = new java.util.concurrent.atomic.AtomicBoolean(true);
        SessionStorePort store = (SessionStorePort) Proxy.newProxyInstance(
            TurnRunnerLeaseLeakTest.class.getClassLoader(),
            new Class<?>[]{SessionStorePort.class},
            (proxy, method, args) -> {
                if ("visibleEvents".equals(method.getName()) && firstRead.compareAndSet(true, false)) {
                    runnerRef.get().cancel(ACC, SID);
                }
                try {
                    return method.invoke(real, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        var leases = new InMemoryTurnLeaseStore();
        try (var turns = runner(store, leases)) {
            runnerRef.set(turns);
            var sawCancel = new java.util.concurrent.atomic.AtomicBoolean(false);
            var result = turns.run(ACC, SID, ctx -> {
                sawCancel.set(ctx.cancelled());
                return "ok";
            }, null);
            assertTrue(sawCancel.get(), "准备阶段收到的取消请求不能在准备结束后被清掉");
            assertTrue(result.stoppedByUser(), "这一轮必须按已停止收尾");
        }
    }

    /** beginTurn 之后、body 之前的失败：租约释放 + best-effort 写失败态（不残留 RUNNING）。 */
    @Test
    void failureAfterBeginTurnReleasesLeaseAndWritesFailedState() throws Exception {
        var real = new SessionStore(new InMemorySessionRepository());
        var leases = new FailingClearStallLeaseStore();
        try (var turns = runner(real, leases)) {
            assertThrows(IllegalStateException.class,
                () -> turns.run(ACC, SID, ctx -> "never", null));

            assertFalse(leases.isRunning(KEY), "准备阶段失败必须释放会话闸");
            assertEquals(SessionStore.TurnState.IDLE,
                real.turnState(ACC, SID), "beginTurn 已写 RUNNING，兜底必须写回 IDLE");
            var states = real.events(ACC, SID).stream()
                .filter(e -> "turn_state".equals(e.type())).toList();
            var last = states.get(states.size() - 1);
            assertTrue(String.valueOf(last.data().get("error")).contains("clearStall"),
                "失败原因应写进状态事件: " + last.data());
            var second = turns.run(ACC, SID, ctx -> "ok", null);
            assertTrue(second.ok(), second.error());
        }
    }


    /** 执行段 finally 在写状态前自身抛异常：仍必须写回非 RUNNING 并释放租约。 */
    @Test
    void executionFinallyFailureStillFinalizesStateAndReleasesLease() {
        var real = new SessionStore(new InMemorySessionRepository());
        var leases = new ThrowingIsCancelledLeaseStore();
        try (var turns = runner(real, leases)) {
            var result = turns.run(ACC, SID, ctx -> "ok", null);
            assertTrue(result.ok(), result.error());
            assertEquals(SessionStore.TurnState.IDLE,
                real.turnState(ACC, SID), "收尾步骤异常不能把会话留在 RUNNING");
            assertFalse(leases.isRunning(KEY), "收尾步骤异常仍必须释放会话闸");
            var second = turns.run(ACC, SID, ctx -> "ok-2", null);
            assertTrue(second.ok(), second.error());
        }
    }

    private static final class FailingClearStallLeaseStore implements TurnLeaseStore {
        private final InMemoryTurnLeaseStore delegate = new InMemoryTurnLeaseStore();
        private final AtomicInteger failures = new AtomicInteger(1);

        @Override public boolean tryStart(SessionKey key, long generation) {
            return delegate.tryStart(key, generation);
        }
        @Override public void heartbeat(SessionKey key, long generation) {
            delegate.heartbeat(key, generation);
        }
        @Override public void finish(SessionKey key, long generation) {
            delegate.finish(key, generation);
        }
        @Override public boolean isRunning(SessionKey key) {
            return delegate.isRunning(key);
        }
        @Override public boolean cancel(SessionKey key) {
            return delegate.cancel(key);
        }
        @Override public boolean isCancelled(SessionKey key) {
            return delegate.isCancelled(key);
        }
        @Override public void clearCancel(SessionKey key) {
            delegate.clearCancel(key);
        }
        @Override public boolean markStall(SessionKey key) {
            return delegate.markStall(key);
        }
        @Override public void clearStall(SessionKey key) {
            if (failures.getAndDecrement() > 0) {
                throw new IllegalStateException("模拟 clearStall 失败");
            }
            delegate.clearStall(key);
        }
        @Override public int cancellingCount() {
            return delegate.cancellingCount();
        }
    }

    private static final class ThrowingIsCancelledLeaseStore implements TurnLeaseStore {
        private final InMemoryTurnLeaseStore delegate = new InMemoryTurnLeaseStore();
        private final AtomicInteger failures = new AtomicInteger(1);

        @Override public boolean tryStart(SessionKey key, long generation) {
            return delegate.tryStart(key, generation);
        }
        @Override public void heartbeat(SessionKey key, long generation) {
            delegate.heartbeat(key, generation);
        }
        @Override public void finish(SessionKey key, long generation) {
            delegate.finish(key, generation);
        }
        @Override public boolean isRunning(SessionKey key) {
            return delegate.isRunning(key);
        }
        @Override public boolean cancel(SessionKey key) {
            return delegate.cancel(key);
        }
        @Override public boolean isCancelled(SessionKey key) {
            if (failures.getAndDecrement() > 0) {
                throw new IllegalStateException("模拟 isCancelled 失败");
            }
            return delegate.isCancelled(key);
        }
        @Override public void clearCancel(SessionKey key) {
            delegate.clearCancel(key);
        }
        @Override public boolean markStall(SessionKey key) {
            return delegate.markStall(key);
        }
        @Override public void clearStall(SessionKey key) {
            delegate.clearStall(key);
        }
        @Override public int cancellingCount() {
            return delegate.cancellingCount();
        }
    }
}
