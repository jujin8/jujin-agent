package com.jujin.agent.scheduler;

import com.jujin.agent.scheduler.port.SchedulerLeasePort;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * local 单进程的选主租约：总是成功，语义上"本进程就是唯一副本"。
 *
 * <p>这不能用于多副本 —— 两个 local 进程共享数据根时仍会各跑一套调度。cloud
 * profile 必须用 PostgreSQL 实现覆盖它（{@code AgentCloudModule} 的 primary 绑定）。
 */
public final class InMemorySchedulerLease implements SchedulerLeasePort {

    private final AtomicReference<String> owner = new AtomicReference<>();

    @Override
    public boolean tryAcquire(String candidate, long ttlMs) {
        owner.set(candidate);
        return true;
    }

    @Override
    public boolean renew(String candidate, long ttlMs) {
        return candidate != null && candidate.equals(owner.get());
    }

    @Override
    public void release(String candidate) {
        owner.compareAndSet(candidate, null);
    }

    @Override
    public Optional<String> owner() {
        return Optional.ofNullable(owner.get());
    }
}
