package com.jujin.agent.runtime.run;

/**
 * cloud durable queue 的执行租约凭据（fencing token）。
 *
 * <p>{@code ownerId} 是领取 job 的 worker；{@code attempt} 是队列每次 claim 递增的尝试号。
 * 同一 worker 重新领取同一 job 时 attempt 也会变化，因此 ownerId + attempt 联合起来
 * 能唯一标识一次执行，防止旧执行线程在新 owner 接管后继续写共享终态。
 */
public record RunLease(String ownerId, int attempt) {

    public RunLease {
        if (ownerId == null || ownerId.isBlank()) {
            throw new IllegalArgumentException("RunLease.ownerId 不得为空");
        }
        if (attempt <= 0) {
            throw new IllegalArgumentException("RunLease.attempt 必须 > 0");
        }
    }
}
