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
    /** 出队凭证代数：只有当前 claim 能 settle，迟到的旧任务不能把新队首顶掉。 */
    private final java.util.concurrent.atomic.AtomicLong claimGeneration =
        new java.util.concurrent.atomic.AtomicLong();
    private final Map<SessionKey, Claim> claims = new ConcurrentHashMap<>();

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

    /**
     * 出队并取得凭证。与 {@link #poll} 的区别：调用方**必须** {@link #settle}。
     *
     * <p>这是"已出队但流启动失败"的兜底：失败时 settle(false) 把原条目放回队首，
     * 不再依赖每个调用方自己记得 offerFront。
     */
    public Claim claim(SessionKey key) {
        if (key == null) return null;
        synchronized (this) {
            // 同一会话已有未结凭证：不能再取一条。旧实现会直接覆盖 claims，
            // 前一个 drain 的 settle 因此返回 false、它手里的条目静默丢失。
            // 队列里的条目留给当前/下一轮 drain；旧凭证由它的 finally 结清。
            if (claims.containsKey(key)) return null;
            Item item = backend.poll(key);
            if (item == null) return null;
            var c = new Claim(item, claimGeneration.incrementAndGet(), key);
            claims.put(key, c);
            return c;
        }
    }

    /**
     * 结清出队凭证。ok=true 表示这一条已被本轮消费（无论业务成功/失败）；
     * ok=false 表示流根本没启动，把原文放回队首等待下一次。
     *
     * @return true = 本次凭证仍是当前凭证；false = 已被新一轮 claim 取代（旧结果作废）
     */
    public boolean settle(Claim claim, boolean ok) {
        if (claim == null) return false;
        synchronized (this) {
            if (claims.get(claim.key()) != claim) return false;
            claims.remove(claim.key());
            if (!ok) backend.offerFront(claim.item());
            return true;
        }
    }

    /** 当前被 claim 但尚未 settle 的条数（观测/状态用）。 */
    public int inFlight(SessionKey key) {
        return key != null && claims.containsKey(key) ? 1 : 0;
    }

    public int size(SessionKey key) {
        return backend.size(key);
    }

    public void restore(String accountId, String sessionId,
                        java.util.List<Item> items, boolean wasPaused) {
        synchronized (this) { claims.remove(SessionKey.of(accountId, sessionId)); }
        backend.restore(accountId, sessionId, items, wasPaused);
    }

    public java.util.List<Item> peekAll(SessionKey key) {
        return backend.peekAll(key);
    }

    /** 永久删除会话时清空队列及暂停状态。 */
    public void clear(SessionKey key) {
        synchronized (this) { claims.remove(key); }
        backend.clear(key);
    }

    /** 出队凭证；generation 只用于诊断/日志，不持久化。 */
    public record Claim(Item item, long generation, SessionKey key) {
        public Claim {
            if (item == null) throw new IllegalArgumentException("claim item 不得为空");
            if (key == null) key = SessionKey.of(item.accountId(), item.sessionId());
        }
    }
}
