package com.jujin.agent.assess.run;

import com.jujin.agent.runtime.run.RunHandle;

/** run 状态的人读描述；diagnosis run 与工具层共用同一份措辞。 */
public final class RunDescription {

    private RunDescription() {}

    public static String describe(RunHandle h) {
        long secs = h.elapsedMillis(java.time.Instant.now()) / 1000;
        String head = "run " + h.id().value() + "（" + h.title() + "）";
        return switch (h.status()) {
            case QUEUED -> head + "：**排队中**，还没开始执行 —— 稍后再查，不要重复提交。";
            case RUNNING -> head + "：**执行中**（" + (h.currentStep() == null ? "准备中" : h.currentStep())
                + "，已完成 " + h.stepsDone() + " 步，已用 " + secs + "s）—— 不要重复提交。";
            case SUCCEEDED -> head + "：**已完成**（耗时 " + secs + "s）\n" + h.summary();
            case FAILED -> head + "：**失败**（耗时 " + secs + "s）—— " + h.error()
                + "\n这不是「没有风险」，是这次没跑出来。";
            case CANCELLED -> head + "：**已取消**（主动停止）—— 不是失败，可重新提交。";
            case INTERRUPTED -> head + "：**被中断**（进程退出或重启打断了它）—— 不是诊断失败，"
                + "也不是「没有风险」，可以重新提交。";
            case SKIPPED -> head + "：**未启动**（" + (h.error() == null ? "前置条件不满足" : h.error())
                + "）—— 它根本没有跑，所以既不是失败，也不能当成任何结论。";
        };
    }
}
