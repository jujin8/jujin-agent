package com.jujin.agent.scheduler;

import com.jujin.agent.scheduler.port.SchedulerLeasePort;
import com.jujin.agent.scheduler.port.SchedulerJobPort;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 基础设施调度：选主、续租失败暂停、任务级锁与 run 账本。 */
class SchedulerCoordinatorTest {

    private static final SchedulerCoordinator.Timing TIMING =
        new SchedulerCoordinator.Timing(60_000, 60_000, 60_000);

    private static SchedulerCoordinator coordinator(SchedulerLeasePort lease, SchedulerJobPort jobs) {
        return new SchedulerCoordinator(new ScheduleManager(), lease, jobs,
            SchedulerMode.AUTO, TIMING);
    }

    @Test
    void onlyLeaderStartsAndStandbyTakesOver() {
        var lease = new FakeLease();
        var jobs = new InMemorySchedulerJobs();
        var mgrA = new ScheduleManager();
        var mgrB = new ScheduleManager();
        var a = new SchedulerCoordinator(mgrA, lease, jobs, SchedulerMode.AUTO, TIMING);
        var b = new SchedulerCoordinator(mgrB, lease, jobs, SchedulerMode.AUTO, TIMING);
        a.register("t", "0 0 * * 1", () -> { });
        b.register("t", "0 0 * * 1", () -> { });

        a.start(false);
        assertTrue(a.isLeader(), "第一个副本必须拿到租约");
        assertTrue(mgrA.isRunning(), "leader 必须启动任务执行器");

        b.start(false);
        assertFalse(b.isLeader(), "已有 active 租约时不能双主");
        assertFalse(mgrB.isRunning(), "standby 不能启动任务执行器");
        assertEquals("skipped", mgrB.runNow("t").get("status"),
            "standby 的手动 run 不能绕过 leader 选主");
        assertEquals(false, b.status(5).get("accepting"));

        a.stop();
        b.tick();
        assertTrue(b.isLeader(), "leader 释放后 standby 必须能接管");
        assertTrue(mgrB.isRunning());
        b.stop();
    }

    @Test
    void renewedLeaseLossPausesTriggersUntilTakeover() {
        var lease = new FakeLease();
        var jobs = new InMemorySchedulerJobs();
        var mgr = new ScheduleManager();
        var coordinator = new SchedulerCoordinator(mgr, lease, jobs, SchedulerMode.AUTO, TIMING);
        coordinator.register("t", "0 0 * * 1", () -> { });
        coordinator.start(false);

        lease.allowRenew = false;
        coordinator.tick();
        assertFalse(coordinator.isLeader());
        assertEquals("skipped", mgr.runNow("t").get("status"),
            "丢失租约后必须停止接受新触发");

        lease.allowRenew = true;
        coordinator.tick();
        assertTrue(coordinator.isLeader());
        assertEquals("started", mgr.runNow("t").get("status"),
            "重新拿到租约后必须恢复触发");
        coordinator.stop();
    }

    @Test
    void offModeRegistersNothingAndNeverLeads() {
        var lease = new FakeLease();
        var mgr = new ScheduleManager();
        var coordinator = new SchedulerCoordinator(mgr, lease, new InMemorySchedulerJobs(),
            SchedulerMode.OFF, TIMING);
        coordinator.register("t", "0 0 * * 1", () -> { });
        coordinator.start(false);

        assertFalse(coordinator.isLeader());
        assertFalse(mgr.isRunning());
        assertTrue(mgr.status().isEmpty(), "off 模式不应注册任务");
        assertEquals("off", coordinator.status(5).get("mode"));
    }

    @Test
    void jobLockSkipsDuplicateRunOnAnotherReplica() throws Exception {
        var jobs = new InMemorySchedulerJobs();
        var first = coordinator(new FakeLease(), jobs);
        var second = coordinator(new FakeLease(), jobs);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var runs = new AtomicInteger();

        var running = Thread.ofVirtual().start(first.guarded("collect", () -> {
            runs.incrementAndGet();
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertTrue(started.await(2, TimeUnit.SECONDS));

        second.guarded("collect", runs::incrementAndGet).run();
        assertEquals(1, runs.get(), "第二个副本不能重复执行同一任务");

        release.countDown();
        running.join();
        var latest = jobs.latest("collect").orElseThrow();
        assertEquals("OK", latest.status());
        assertNotNull(latest.finishedAt());
    }

    /** 可控制续租成败的租约，模拟网络分区/长 GC 后租约被抢。 */
    private static final class FakeLease implements SchedulerLeasePort {
        private String owner;
        private long expiresAt;
        volatile boolean allowRenew = true;

        @Override
        public synchronized boolean tryAcquire(String candidate, long ttlMs) {
            long now = System.currentTimeMillis();
            if (owner != null && expiresAt > now && !owner.equals(candidate)) return false;
            owner = candidate;
            expiresAt = now + ttlMs;
            return true;
        }

        @Override
        public synchronized boolean renew(String candidate, long ttlMs) {
            if (!allowRenew) return false;
            long now = System.currentTimeMillis();
            if (candidate == null || !candidate.equals(owner) || expiresAt <= now) return false;
            expiresAt = now + ttlMs;
            return true;
        }

        @Override
        public synchronized void release(String candidate) {
            if (candidate != null && candidate.equals(owner)) {
                owner = null;
                expiresAt = 0;
            }
        }

        @Override
        public synchronized Optional<String> owner() {
            return expiresAt > System.currentTimeMillis()
                ? Optional.ofNullable(owner) : Optional.empty();
        }
    }
}
