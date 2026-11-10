package com.jujin.agent.quant.factor;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 预处理全局状态 — 独立于 DI scope，各步骤各自公布进度。
 *
 * <p>任意步骤通过 {@link #step(String)} 获取自己的进度跟踪器，
 * 读写 volatile 字段即可。handler 端通过相同方式读取。
 *
 * <pre>{@code
 * // 写入方（FactorPrecomputeService）
 * var s = PrecomputeGlobals.step("factor");
 * s.running = true;
 * s.total = allCodes.size();
 * s.done = counter;
 *
 * // 读取方（PrecomputeStatus handler）
 * var s = PrecomputeGlobals.step("factor");
 * if (s.running) { ... }
 * }</pre>
 */
public final class PrecomputeGlobals {
    private PrecomputeGlobals() {}

    private static final ConcurrentHashMap<String, StepProgress> STEPS = new ConcurrentHashMap<>();

    /** 获取某步骤的进度跟踪器（首次调用自动创建）。 */
    public static StepProgress step(String name) {
        return STEPS.computeIfAbsent(name, k -> new StepProgress());
    }

    public static final class StepProgress {
        public volatile boolean running = false;
        public volatile int total = 0;
        public volatile int done = 0;
    }
}
