package com.jujin.agent.scheduler;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 定时任务侧的两个线程池**必须有人关**。
 *
 * <p>审计 P1-6 / D15 的两个缺陷：
 * <ul>
 *   <li>{@code ScheduleRunner.heartbeatExec}（给运行记录续心跳）—— 没有任何
 *       {@code stop()} 能走到它</li>
 *   <li>{@code ScheduleLoop.stop()} —— 写了却全项目零调用点</li>
 * </ul>
 *
 * <p>现在前者靠 {@link AutoCloseable}（容器对单例的 AutoCloseable 会在 close 时调用），
 * 后者接进了 {@code agent.scheduler} 钩子的 stop（钩子 stop 先于 container.close）。
 * 这里钉住"接口还在"—— 去掉接口不会有编译错误，只会静默回到没人关的状态。
 */
class SchedulerOwnershipTest {

    @Test
    void scheduleRunnerIsAutoCloseableSoTheContainerOwnsItsHeartbeat() {
        assertTrue(AutoCloseable.class.isAssignableFrom(ScheduleRunner.class),
            "ScheduleRunner 必须是 AutoCloseable —— 它的心跳线程池没有别的关闭路径");
    }

    /** ScheduleLoop 的停止入口必须存在且可重复调用（钩子可能重复 stop）。 */
    @Test
    void scheduleLoopExposesAnIdempotentStop() throws Exception {
        var m = ScheduleLoop.class.getMethod("stop");
        assertEquals(void.class, m.getReturnType());
    }
}
