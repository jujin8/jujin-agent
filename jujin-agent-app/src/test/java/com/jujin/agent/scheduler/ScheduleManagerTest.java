package com.jujin.agent.scheduler;

import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * cron 解析/认领表 — 钉住周日 0/7、越界响亮、runNow 非阻塞与 CAS 重叠闸。
 */
class ScheduleManagerTest {

    private static long delay(String cron) {
        // computeDelay 是包私有静态 — 直接经 register 语义验证
        ScheduleManager m = new ScheduleManager();
        m.register("t", cron, () -> {});
        return 0; // register 即校验；非法在这里抛
    }

    @Test
    void sundayAcceptedAsZeroAndSeven() {
        assertDoesNotThrow(() -> delay("0 6 * * 0"));
        assertDoesNotThrow(() -> delay("0 6 * * 7"));
    }

    @Test
    void malformedCronFailsAtRegistration() {
        assertThrows(IllegalArgumentException.class, () -> delay("99 6 * * 1-5")); // 分钟越界
        assertThrows(IllegalArgumentException.class, () -> delay("0 6 * * 1-5 extra")); // 段数
        assertThrows(IllegalArgumentException.class, () -> delay("abc 6 * * *")); // 非数
        assertThrows(IllegalArgumentException.class, () -> delay("0 6 * * 8")); // dow 越界
    }

    @Test
    void runNowIsAsyncAndGuardsOverlap() throws Exception {
        ScheduleManager m = new ScheduleManager();
        var gate = new java.util.concurrent.CountDownLatch(1);
        var started = new AtomicInteger();
        m.register("slow", "5 3 * * 1-5", () -> { started.set(1); try { gate.await(); } catch (InterruptedException ignored) {} });
        var r = m.runNow("slow");
        assertEquals("started", r.get("status"), "runNow 必须非阻塞返回");
        assertEquals("skipped", m.runNow("slow").get("status"), "CAS 闸必须拒绝重叠执行");
        gate.countDown();
    }

    @Test
    void runNowEndsProgressOnSuccess() throws Exception {
        ScheduleManager m = new ScheduleManager();
        var done = new java.util.concurrent.CountDownLatch(1);
        m.register("progress-ok", "5 3 * * 1-5", done::countDown);
        assertEquals("started", m.runNow("progress-ok").get("status"));
        assertTrue(done.await(2, java.util.concurrent.TimeUnit.SECONDS));

        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        while (TaskProgress.snapshot("progress-ok").running() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        var snap = TaskProgress.snapshot("progress-ok");
        assertFalse(snap.running(), "成功路径也必须 TaskProgress.end，否则 /status 永久 running");
        assertTrue(snap.lastOk());
    }

    @Test
    void unknownTaskReportsError() {
        ScheduleManager m = new ScheduleManager();
        assertNotNull(m.runNow("nope").get("error"));
    }
}
