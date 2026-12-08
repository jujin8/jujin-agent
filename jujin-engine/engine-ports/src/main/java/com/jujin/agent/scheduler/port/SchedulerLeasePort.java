package com.jujin.agent.scheduler.port;

import java.util.Optional;

/**
 * 基础设施调度器的**副本级**选主租约。
 *
 * <p>只有拿到租约的副本注册并启动 collect/batch 等任务；续租失败说明另一个副本
 * 可能已经接管，本副本必须停止接受新触发（不强行杀正在跑的任务）。租约实现必须
 * 是跨进程可见的：local 单进程用内存实现，cloud 用 PostgreSQL 单行表。
 */
public interface SchedulerLeasePort {

    /** 尝试取得或续到本副本名下；已有其他 owner 且未过期时返回 false。 */
    boolean tryAcquire(String owner, long ttlMs);

    /** 只有当前 owner 且租约未过期时续租成功。 */
    boolean renew(String owner, long ttlMs);

    /** 释放租约；不是当前 owner 时 no-op。 */
    void release(String owner);

    /** 当前 owner（租约过期后为空）。 */
    Optional<String> owner();
}
