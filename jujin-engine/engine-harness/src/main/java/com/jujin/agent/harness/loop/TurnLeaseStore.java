package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.session.SessionKey;

/**
 * 一轮对话的运行态租约：会话闸、取消标记、看门狗已通知标记。
 *
 * <p>本地实现是内存 map；cloud 实现是共享 Postgres 表。TurnRunner 只依赖本接口，
 * 多副本时任意副本都能看到“这个会话正在跑/已被请求停止”。
 */
public interface TurnLeaseStore {

    boolean tryStart(SessionKey key, long generation);

    void heartbeat(SessionKey key, long generation);

    void finish(SessionKey key, long generation);

    boolean isRunning(SessionKey key);

    boolean cancel(SessionKey key);

    boolean isCancelled(SessionKey key);

    void clearCancel(SessionKey key);

    /** @return 是否是第一次标记（用来决定要不要发 stalled 事件）。 */
    boolean markStall(SessionKey key);

    void clearStall(SessionKey key);

    int cancellingCount();
}
