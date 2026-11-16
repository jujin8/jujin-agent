package com.jujin.agent.harness.loop;

import com.jujin.agent.session.SessionStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.agent.runtime.session.SessionKey;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 每会话一条**有界输入队列** —— 忙的时候把用户的新消息先接住，跑完再补。
 *
 * <h2>为什么需要</h2>
 * 在此之前忙就是拒绝（409 / 429）：用户连发两条，第二条被丢掉；
 * 而人说话本来就不是一问一答 —— "等一下，还有个条件" 是最常见的用法。
 *
 * <h2>谁来跑队列</h2>
 * **跑完一轮的那个线程自己继续取队头**（不额外起调度器）。这样天然串行：
 * 同一会话永远只有一条执行线，不需要再加锁，也不会出现两条流并发的历史包袱。
 *
 * <h2>为什么有界</h2>
 * 无界队列在"用户按住发送"时会吃光内存，而且积压几百条本来也没有意义。
 * 满了明确拒绝（调用方回 429），比静默堆积诚实。
 *
 * <h2>重启怎么办</h2>
 * 队列**落盘**（{@link Sink}，每会话一个 {@code queue.json}）：重启丢的是内存，
 * 不是用户说出口的话。恢复时一律**置为暂停**，理由见 {@link #restore}。
 */
public final class TurnQueue {

    /** 单会话排队上限。 */
    public static final int MAX_PER_SESSION = 8;

    private final TurnQueueBackend backend;

    /** 纯内存队列（不落盘）—— 测试、以及没装配存储的场景。 */
    public TurnQueue() {
        this(new InMemoryTurnQueueBackend(null));
    }

    /**
     * 生产装配：队列落在会话目录里（{@code queue.json}）。
     */
    @com.jujin.freeway.ioc.annotation.Inject
    public TurnQueue(com.jujin.agent.session.SessionStorePort store) {
        this(new InMemoryTurnQueueBackend(store == null ? null
            : (accountId, sessionId, items, paused) -> store.saveQueue(accountId, sessionId,
                new com.jujin.agent.session.SessionStore.SavedQueue(items.stream()
                    .map(i -> new com.jujin.agent.session.SessionStore.QueuedItem(
                        i.message(), i.hitl(), i.at(), i.messageWritten()))
                    .toList(), paused))));
    }

    /** 直接给一个落盘出口（测试用）。 */
    public static TurnQueue withSink(Sink sink) {
        return new TurnQueue(new InMemoryTurnQueueBackend(sink));
    }

    /** 云/自定义后端。 */
    public TurnQueue(TurnQueueBackend backend) {
        this.backend = backend == null ? new InMemoryTurnQueueBackend(null) : backend;
    }

    /**
     * 一条待跑的输入。
     *
     * @param at 入队时刻 —— 只用于诊断（"重启时这条积压了多久"），不参与任何排序
     */
    public record Item(String accountId, String sessionId, String message, boolean hitl, long at,
                       boolean messageWritten) {
        public Item(String accountId, String sessionId, String message, boolean hitl) {
            this(accountId, sessionId, message, hitl, System.currentTimeMillis(), false);
        }

        public Item(String accountId, String sessionId, String message, boolean hitl, long at) {
            this(accountId, sessionId, message, hitl, at, false);
        }

        public boolean alreadyWritten() {
            return messageWritten;
        }
    }

    /** 落盘出口（可空 = 纯内存）。 */
    public interface Sink {
        void save(String accountId, String sessionId, java.util.List<Item> items, boolean paused);
    }

    /** @return 队列位置（1 = 下一个就跑）；{@code -1} 表示队列已满 */
    public int offer(Item item) {
        return backend.offer(item);
    }

    /** 放回队首（抢闸失败时用，保持先进先出）。 */
    public void offerFront(Item item) {
        backend.offerFront(item);
    }

    public void pause(SessionKey key) {
        backend.pause(key);
    }

    public void resume(SessionKey key) {
        backend.resume(key);
    }

    public boolean isPaused(SessionKey key) {
        return backend.isPaused(key);
    }

    public Item poll(SessionKey key) {
        return backend.poll(key);
    }

    public int size(SessionKey key) {
        return backend.size(key);
    }

    public void restore(String accountId, String sessionId,
                        java.util.List<Item> items, boolean wasPaused) {
        backend.restore(accountId, sessionId, items, wasPaused);
    }

    public java.util.List<Item> peekAll(SessionKey key) {
        return backend.peekAll(key);
    }

    /** 永久删除会话时清空队列及暂停状态。 */
    public void clear(SessionKey key) {
        backend.clear(key);
    }
}
