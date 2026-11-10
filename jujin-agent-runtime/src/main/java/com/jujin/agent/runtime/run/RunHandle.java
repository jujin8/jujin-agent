package com.jujin.agent.runtime.run;

import java.time.Instant;

/**
 * 一次 run 的可观察快照 —— **只读、不可变**，由 {@link RunStore} 产出。
 *
 * <p>为什么是快照而不是可变对象：run 可能被多个读者同时看（工具、HTTP、SSE、启动钩子）。
 * 可变 handle 会让"我读到的状态"取决于读的时机，而排查恰恰需要"那个时刻它是什么样"。
 *
 * @param id         标识
 * @param kind       **领域自己起的名字**（{@code diagnosis.full}）。runtime 不认识任何具体 kind ——
 *                   它一旦认识领域，"与框架无关"这句话就不成立了
 * @param accountId  归属账户（账户是分区，不是过滤：写入时用它定位库与目录）
 * @param title      人读的一行标题（工具输出与界面直接显示）
 * @param status     当前状态
 * @param createdAt  提交时间
 * @param startedAt  开始执行时间（{@link RunStatus#QUEUED} 时为空）
 * @param finishedAt 结束时间（非终态时为空）
 * @param currentStep 当前步骤名（可空；**不估剩余时间** —— 每步耗时能差两个数量级）
 * @param stepsDone  已完成的步骤数
 * @param summary    结果摘要（成功时给结论，失败时可为空）
 * @param error      失败/中断的原因（{@link RunStatus#FAILED} 时**必须**非空）
 */
public record RunHandle(RunId id, String kind, String accountId, String title, RunStatus status,
                        Instant createdAt, Instant startedAt, Instant finishedAt,
                        String currentStep, int stepsDone, String summary, String error) {

    public RunHandle {
        if (id == null) throw new IllegalArgumentException("runId 不得为空");
        if (kind == null || kind.isBlank()) throw new IllegalArgumentException("kind 不得为空");
        if (status == null) throw new IllegalArgumentException("status 不得为空");
        if (createdAt == null) throw new IllegalArgumentException("createdAt 不得为空");
        // 失败必须有原因 —— 只说"失败"的记录，看的人还得自己去翻日志
        if (status == RunStatus.FAILED && (error == null || error.isBlank())) {
            throw new IllegalArgumentException("FAILED 必须带 error（run " + id + "）");
        }
        boolean terminal = status.terminal();
        if (terminal && finishedAt == null) {
            throw new IllegalArgumentException("终态必须有 finishedAt（run " + id + "）");
        }
        if (!terminal && finishedAt != null) {
            throw new IllegalArgumentException("非终态不得有 finishedAt（run " + id + "）");
        }
    }

    public boolean terminal() {
        return status.terminal();
    }

    /** 用时（毫秒）：未开始返回 0，未结束按"到现在"算。 */
    public long elapsedMillis(Instant now) {
        if (startedAt == null) return 0;
        Instant end = finishedAt != null ? finishedAt : now;
        return Math.max(0, end.toEpochMilli() - startedAt.toEpochMilli());
    }
}
