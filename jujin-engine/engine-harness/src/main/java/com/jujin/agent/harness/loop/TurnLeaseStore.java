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

    /** 租约是否仍由该 generation 持有（未过期且未被新 generation 接管）。 */
    default boolean isOwner(SessionKey key, long generation) {
        return isRunning(key);
    }

    boolean cancel(SessionKey key);

    boolean isCancelled(SessionKey key);

    void clearCancel(SessionKey key);

    /**
     * 只清理属于本轮租约的取消标记。
     *
     * <p>多副本下旧轮的收尾可能晚于新轮开始：旧轮若按 key 无条件清标记，会把用户
     * 对新轮发出的 Stop 一起抹掉。带 generation 的实现应按租约代数条件清理；
     * 默认委托给旧方法，兼容测试替身/单实现。
     */
    default void clearCancel(SessionKey key, long generation) {
        clearCancel(key);
    }

    /** @return 是否是第一次标记（用来决定要不要发 stalled 事件）。 */
    boolean markStall(SessionKey key);

    /**
     * 只标记属于本轮租约的卡住状态。
     *
     * <p>旧 worker 的租约被接管后，心跳线程可能比新轮晚一拍：它既不能给新轮
     * 打 stall 标记（会吞掉新轮第一次卡住通知），也不能清掉新轮的标记。
     */
    default boolean markStall(SessionKey key, long generation) {
        return markStall(key);
    }

    void clearStall(SessionKey key);

    /** 只清理属于本轮租约的卡住标记；默认委托旧方法，兼容测试替身。 */
    default void clearStall(SessionKey key, long generation) {
        clearStall(key);
    }

    int cancellingCount();
}
