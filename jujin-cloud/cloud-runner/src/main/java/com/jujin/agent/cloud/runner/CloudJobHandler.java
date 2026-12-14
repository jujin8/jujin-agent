package com.jujin.agent.cloud.runner;

import com.jujin.agent.runtime.run.RunJobDispatch;

/**
 * Cloud Runner 的领域执行插件。
 *
 * <p>Worker 只负责 queue/lease/retry 这些跨领域机械动作；每种能力只实现一份
 * handler，local inline 路径与 cloud runner 路径调用同一套能力服务。
 */
public interface CloudJobHandler {

    String kind();

    /** 执行一次已领取的 job。异常表示本次执行失败，由 Runner 统一决定 retry/终态。 */
    void execute(RunJobDispatch.Job job, int attempt) throws Exception;

    /** 领域状态是否已经终态；已终态时 Runner 不应再 retry。 */
    default boolean terminal(RunJobDispatch.Job job) {
        return false;
    }

    /** 达到最大尝试次数时，把领域状态落为失败。 */
    default void fail(RunJobDispatch.Job job, String reason) { }

    /** 心跳时观察共享取消/状态；不要在这里做长耗时操作。 */
    default void onHeartbeat(RunJobDispatch.Job job) { }

    /**
     * Runner 检测到租约丢失（心跳返回 false）时回调。
     *
     * <p>此时任务可能已被另一副本领取；handler 应尽快停止本地执行并**不要**再写
     * 共享终态（不能调 cancel/fail/complete）。Runner 随后会中断执行线程并跳过
     * {@code finishOrRetry}。实现必须短小（best-effort，异常会被 Runner 吞掉）。
     */
    default void onLeaseLost(RunJobDispatch.Job job) { }
}
