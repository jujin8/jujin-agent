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
 * <h2>重启怎么办</h2>
 * 队列**落盘**（{@link Sink}，每会话一个 {@code queue.json}）：重启丢的是内存，
 * 不是用户说出口的话。恢复时一律**置为暂停**，理由见 {@link #restore}。
 */
public final class TurnQueue {

    /** 单会话排队上限。 */
    public static final int MAX_PER_SESSION = 8;

    /** 纯内存队列（不落盘）—— 测试、以及没装配存储的场景。 */
    public TurnQueue() {
        this((Sink) null);
    }

    /**
     * 生产装配：队列落在会话目录里（{@code queue.json}）。
     *
     * <p>为什么由这里转一道而不是让 {@code SessionStore} 认识 {@link Item}：
     * 队列的形状是 harness 的事，存储只该知道"一份可以整体替换的快照"。
     */
    @com.jujin.freeway.ioc.annotation.Inject
    public TurnQueue(com.jujin.agent.data.session.SessionStore store) {
        this(store == null ? null : (accountId, sessionId, items, paused) ->
            store.saveQueue(accountId, sessionId, new com.jujin.agent.data.session.SessionStore
                .SavedQueue(items.stream()
                    .map(i -> new com.jujin.agent.data.session.SessionStore.QueuedItem(
                        i.message(), i.hitl(), i.at(), i.messageWritten()))
                    .toList(), paused)));
    }

    /** 直接给一个落盘出口（测试用）。 */
    public static TurnQueue withSink(Sink sink) {
        return new TurnQueue(sink);
    }

    private TurnQueue(Sink sink) {
        this.sink = sink;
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

        /**
         * 排队项是否**已经写过** user 消息事件。
         *
         * <p>普通排队消息是轮到时才写（提前写会与它真正发生的时间错位）。
         * 但插话转来的条目在投递当时就写过了 —— 它确实发生在那一刻。
         * 不标记就会写第二条：用户会看到自己说的话在时间线上出现两次，
         * 历史里也会被模型当成说了两遍。
         */
        public boolean alreadyWritten() {
            return messageWritten;
        }
    }

    /**
     * 落盘出口（可空 = 纯内存，测试与无存储装配时用）。
     *
     * <p>做成回调而不是直接依赖 {@code SessionStore}：队列是 harness 的概念，
     * 存储长什么样由装配层决定，这里只负责"状态一变就说一声"。
     */
    public interface Sink {
        /** 该会话的队列整体变了 —— 覆盖写这份快照。 */
        void save(String accountId, String sessionId, java.util.List<Item> items, boolean paused);
    }

    private final Map<String, Deque<Item>> queues = new ConcurrentHashMap<>();
    /** sessionId → accountId（落盘要按账户分区，而队列接口只带 sessionId）。 */
    private final Map<String, String> accountOf = new ConcurrentHashMap<>();
    private final Sink sink;

    /**
     * 被暂停的会话 —— **Stop 之后队列不再自动续跑**。
     *
     * <p>为什么不能"停止即清空"：用户按停止常常只是"先看看/改个条件"，排队的那几条
     * 还是想要的。也不能"停止后新消息自动放行旧队列"：那等于把用户明确按下的停止
     * 悄悄撤销掉（cindy 的注释写得很直白：不许新输入静默释放旧队列）。
     * 所以暂停只能由**显式的继续动作**解除。
     */
    private final java.util.Set<String> paused = ConcurrentHashMap.newKeySet();

    /**
     * 入队。
     *
     * @return 队列位置（1 = 下一个就跑）；{@code -1} 表示队列已满
     */
    public int offer(Item item) {
        accountOf.put(item.sessionId(), item.accountId());
        var q = queues.computeIfAbsent(item.sessionId(), k -> new ArrayDeque<>());
        int pos;
        synchronized (q) {
            if (q.size() >= MAX_PER_SESSION) return -1;
            q.addLast(item);
            pos = q.size();
        }
        persist(item.sessionId());
        return pos;
    }

    /** 放回队首（抢闸失败时用，保持先进先出）。 */
    public void offerFront(Item item) {
        accountOf.put(item.sessionId(), item.accountId());
        var q = queues.computeIfAbsent(item.sessionId(), k -> new ArrayDeque<>());
        synchronized (q) {
            q.addFirst(item);
        }
        persist(item.sessionId());
    }

    /** 暂停该会话的队列（Stop 时调用）。幂等。 */
    public void pause(String sessionId) {
        if (sessionId == null) return;
        paused.add(sessionId);
        persist(sessionId);
    }

    /** 恢复（用户显式"继续发送"时调用）。幂等。 */
    public void resume(String sessionId) {
        if (sessionId == null) return;
        paused.remove(sessionId);
        persist(sessionId);
    }

    public boolean isPaused(String sessionId) {
        return sessionId != null && paused.contains(sessionId);
    }

    /** 取队头；空队列或**已暂停**时返回 null（暂停期间队列不动）。 */
    public Item poll(String sessionId) {
        if (isPaused(sessionId)) return null;
        var q = queues.get(sessionId);
        if (q == null) return null;
        Item head;
        synchronized (q) {
            head = q.pollFirst();
        }
        if (head != null) persist(sessionId);   // 取走也要落盘，否则重启会重跑一遍
        return head;
    }

    /** 当前排队条数（观测/测试用）。 */
    public int size(String sessionId) {
        var q = queues.get(sessionId);
        if (q == null) return 0;
        synchronized (q) {
            return q.size();
        }
    }

    /**
     * 从磁盘恢复该会话的队列（启动时调用）。
     *
     * <p><b>恢复后一律置为暂停</b>，哪怕落盘时没暂停。理由：重启意味着中间隔了一段
     * 未观察的时间，队列里的消息可能已经过时；而它们一旦跑起来是要花模型钱、可能产生
     * 外部副作用的（存报告、建定时任务）。自动开跑等于替用户做决定，
     * 所以恢复只负责"让它们还在、且能被看见"，跑不跑由用户 {@code /continue} 决定。
     * 这也和 Stop 的语义是同一个概念，不引入第二套。
     *
     * <p>{@code wasPaused} 只用于日志判断（是不是"本来就停着"），恢复后的状态一律是暂停。
     */
    public void restore(String accountId, String sessionId, java.util.List<Item> items, boolean wasPaused) {
        if (accountId == null || sessionId == null) return;
        accountOf.put(sessionId, accountId);
        var q = queues.computeIfAbsent(sessionId, k -> new ArrayDeque<>());
        synchronized (q) {
            q.clear();
            for (var it : items) {
                if (q.size() >= MAX_PER_SESSION) break;
                q.addLast(it);
            }
        }
        paused.add(sessionId);   // 恢复即暂停：见方法说明
        // 把"已恢复且暂停"写回去：否则下次启动读到的是旧的 paused=false，
        // 会以为是从没停过的队列（实际差别在人的预期上，不在代码里 —— 恢复永远暂停）
        persist(sessionId);
    }

    /** 把该会话的当前快照交给 {@link Sink}（没装配 Sink 就什么都不做）。 */
    private void persist(String sessionId) {
        if (sink == null || sessionId == null) return;
        String accountId = accountOf.get(sessionId);
        if (accountId == null) return;   // 不知道属于谁就没法定位账户分区
        var q = queues.get(sessionId);
        java.util.List<Item> items;
        if (q == null) {
            items = java.util.List.of();
        } else {
            synchronized (q) {
                items = java.util.List.copyOf(q);
            }
        }
        try {
            // 没有待跑的就不留文件：只剩一个暂停位会让会话列表永远显示"队列暂停"，
            // 而它对应的是"当时按过停止"，重启后没有意义
            sink.save(accountId, sessionId, items, !items.isEmpty() && isPaused(sessionId));
        } catch (RuntimeException e) {
            // 落盘失败不能反过来把一轮对话搞死：内存里的队列还在，只是重启后会丢
            org.slf4j.LoggerFactory.getLogger(TurnQueue.class)
                .warn("队列落盘失败 session={}: {}", sessionId, e.getMessage());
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
