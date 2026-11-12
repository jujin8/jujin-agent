package com.jujin.agent.harness.loop;

/** 跨副本全局异步并发槽（默认 2 个）；本地内存 / cloud Postgres。 */
public interface AsyncSlotStore {

    /** 尝试占一个槽；返回槽号，满了返回 -1。 */
    int tryAcquire(String owner, long ttlMs);

    void release(int slot, String owner);

    boolean touch(int slot, String owner, long ttlMs);
}
