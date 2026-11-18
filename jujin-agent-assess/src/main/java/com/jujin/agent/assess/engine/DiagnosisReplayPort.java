package com.jujin.agent.assess.engine;

import com.jujin.agent.storage.Market;

import java.time.LocalDate;

/**
 * LLM 历史重放的执行端口 —— 异步编排（{@code DiagnosisReplayRunService}）只依赖它。
 *
 * <p>为什么单独抽端口：重放本身就是"逐日跑完整 DAG"，测试异步编排时不该真的去调模型；
 * 同时把"计划几天"与"跑一天"分成两个动作，提交时可以先算预算（只读 K 线、不调 LLM），
 * 再决定是否接受这个长任务。
 */
public interface DiagnosisReplayPort {

    /**
     * 计划重放多少个交易日（只读 K 线，不调 LLM）。
     *
     * <p>口径必须与 {@link #run} 完全一致：区间内的交易日、跳过没有未来
     * {@code FORWARD_DAYS} 根 K 线的日期、并截断到单股上限。
     */
    int plannedDays(String code, Market market, LocalDate from, LocalDate to);

    /** 逐日重放；{@code sink} 返回 false（取消/预算）时停下。 */
    DiagnosisReplayService.ReplayStats run(String code, Market market, LocalDate from, LocalDate to,
                                           StepSink sink);

    /** 逐日回调：跑之前问"还要不要继续"，跑之后报进度。 */
    interface StepSink {
        /** @return false = 不再跑下一天（取消/预算）。 */
        boolean beforeDay(int done, int total, LocalDate date);

        /** 一天跑完后的进度回报（诊断失败时不会调用）。 */
        default void afterDay(int done, int total, LocalDate date) {}
    }
}
