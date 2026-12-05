package com.jujin.agent.assess;

import com.jujin.agent.assess.contract.PipelineContract;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 复现 PipelineContract.validate() 在 debate:bear_2 上的挂起（FIXME: PipelineAssembly.ensureReady）。
 * 用 PipelineAssembly 注册的完整 marker 集驱动 validate，10s 超时防真挂起。
 */
class PipelineContractHangReproTest {

    /** 与 PipelineAssembly.registerMarkers 一致的 marker 全集（DEBATE=3 轮 / RISK=2 轮）。 */
    static Set<String> activeMarkers() {
        var set = new java.util.HashSet<String>(Set.of(
            "core:collect", "core:quality_gate", "core:assumptions", "core:manager",
            "core:stage_catalyst", "core:plan", "core:trader", "core:completeness", "core:pm",
            "core:neutral_debate", "core:observer",
            "analyst:technical", "analyst:fundamentals", "analyst:sentiment", "analyst:news",
            "analyst:policy", "analyst:lockup", "analyst:hot_money"));
        for (int r = 0; r < 3; r++) {
            set.add("debate:bull_" + r);
            set.add("debate:bear_" + r);
        }
        for (int r = 0; r < 2; r++) {
            set.add("risk:aggressive_" + r);
            set.add("risk:conservative_" + r);
            set.add("risk:neutral_" + r);
        }
        return set;
    }

    @Test
    void validateDoesNotHang() throws Exception {
        // 在独立线程跑 validate，主线程 10s 超时检测挂起
        var done = new java.util.concurrent.atomic.AtomicBoolean(false);
        var error = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var thread = new Thread(() -> {
            try {
                PipelineContract.validate(activeMarkers());
                done.set(true);
            } catch (Throwable t) {
                error.set(t);
            }
        }, "contract-validate");
        thread.setDaemon(true);
        thread.start();
        boolean finished = done.get();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!finished && System.nanoTime() < deadline) {
            Thread.sleep(50);
            finished = done.get();
        }
        if (!finished) {
            var t = error.get();
            if (t != null) {
                throw new AssertionError("validate 抛异常（非挂起）: " + t, t);
            }
            // 打印挂起线程栈定位死循环
            var frames = thread.getStackTrace();
            var sb = new StringBuilder("=== validate 挂起线程栈 ===\n");
            for (var f : frames) {
                sb.append("  at ").append(f.getClassName()).append(".").append(f.getMethodName())
                    .append(f.getLineNumber() > 0 ? ":" + f.getLineNumber() : "").append("\n");
            }
            java.nio.file.Files.writeString(
                java.nio.file.Path.of("target", "hang-stack.txt"), sb.toString());
            System.out.println("stack written to target/hang-stack.txt");
            thread.interrupt();
            throw new AssertionError("PipelineContract.validate 挂起（10s 未返回）");
        }
        assertTrue(finished, "validate 应在 10s 内完成");
    }
}
