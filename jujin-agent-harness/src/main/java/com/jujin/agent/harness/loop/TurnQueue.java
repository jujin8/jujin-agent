package com.jujin.agent.harness.loop;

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
 * <p>只在内存里：进程重启后队列丢失 —— 用户看到的是"消息没发出去"，
 * 而不是"以为在排队其实永远不会跑"。持久化是后续步骤。
 */
public final class TurnQueue {

    /** 单会话排队上限。 */
    public static final int MAX_PER_SESSION = 8;

    /** 一条待跑的输入。 */
    public record Item(String accountId, String sessionId, String message, boolean hitl) { }

    private final Map<String, Deque<Item>> queues = new ConcurrentHashMap<>();

    /**
     * 入队。
     *
     * @return 队列位置（1 = 下一个就跑）；{@code -1} 表示队列已满
     */
    public int offer(Item item) {
        var q = queues.computeIfAbsent(item.sessionId(), k -> new ArrayDeque<>());
        synchronized (q) {
            if (q.size() >= MAX_PER_SESSION) return -1;
            q.addLast(item);
            return q.size();
        }
    }

    /** 放回队首（抢闸失败时用，保持先进先出）。 */
    public void offerFront(Item item) {
        var q = queues.computeIfAbsent(item.sessionId(), k -> new ArrayDeque<>());
        synchronized (q) {
            q.addFirst(item);
        }
    }

    /** 取队头；空队列返回 null。 */
    public Item poll(String sessionId) {
        var q = queues.get(sessionId);
        if (q == null) return null;
        synchronized (q) {
            return q.pollFirst();
        }
    }

    /** 当前排队条数（观测/测试用）。 */
    public int size(String sessionId) {
        var q = queues.get(sessionId);
        if (q == null) return 0;
        synchronized (q) {
            return q.size();
        }
    }

    /** 队列里还有谁（观测用，按顺序）。 */
    public java.util.List<Item> peekAll(String sessionId) {
        var q = queues.get(sessionId);
        if (q == null) return java.util.List.of();
        synchronized (q) {
            return java.util.List.copyOf(q);
        }
    }
}
