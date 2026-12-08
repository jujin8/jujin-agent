package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.port.WriteGate;

import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * 因子库的**进程级读写闸**：维护（归档/清理/VACUUM）独占，普通读写共享。
 *
 * <p>为什么需要它：归档维护会跨表搬行、删行并 VACUUM 活动库；如果这时回测/预计算
 * 正在读同一张表，SQLite 可能返回半批数据，VACUUM 也会因未结束的读事务失败。
 * {@link WriteGate} 只串行化写，解决不了"写 vs 读"和"整库 VACUUM"的互斥。
 *
 * <p>规则：
 * <ul>
 *   <li>{@link PrecomputedFactorStore} 的公共读写方法取**读锁**；</li>
 *   <li>归档维护（{@link com.jujin.agent.local.storage.maintenance.FactorArchiveMaintenance}）
 *       取**写锁**，期间所有 store 读写等待；</li>
 *   <li>公平锁：等待中的写锁不会被源源不断的读锁饿死。</li>
 * </ul>
 */
public final class FactorStoreAccess {

    private static final ReentrantReadWriteLock LOCK = new ReentrantReadWriteLock(true);

    private FactorStoreAccess() {}

    public static void lockRead() { LOCK.readLock().lock(); }

    public static void unlockRead() { LOCK.readLock().unlock(); }

    public static void lockWrite() { LOCK.writeLock().lock(); }

    public static void unlockWrite() { LOCK.writeLock().unlock(); }

    /** 只读动作（不修改因子库）。 */
    public static <T> T read(Supplier<T> action) {
        lockRead();
        try {
            return action.get();
        } finally {
            unlockRead();
        }
    }

    /** 维护动作：独占因子库（store 读写全部等待）。 */
    public static <T> T write(Supplier<T> action) {
        lockWrite();
        try {
            return action.get();
        } finally {
            unlockWrite();
        }
    }

    public static void write(Runnable action) {
        lockWrite();
        try {
            action.run();
        } finally {
            unlockWrite();
        }
    }

    /** 当前是否有维护任务持有写锁（诊断/测试）。 */
    public static boolean isMaintenanceRunning() {
        return LOCK.isWriteLocked();
    }
}
