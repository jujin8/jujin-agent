package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.core.SteerNote;
import com.jujin.agent.runtime.session.SessionKey;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 每会话一个**有界邮箱** —— 一轮跑着的时候用户补充的话先放这儿。
 *
 * <p>它不是队列：队列是"下一轮要跑的输入"，邮箱是"这一轮中途要并进去的上下文"。
 * 两者混在一起会让"恢复时该注入还是该排队"无法判断（见设计方案 §7）。
 *
 * <h2>为什么有界</h2>
 * 与 {@link TurnQueue} 同理：无界在用户连按时会吃光内存。但这里的上限更小（5 条），
 * 因为每一条都会被拼进上下文 —— 频繁插话是加速上下文膨胀，高频场景本来就该用排队。
 * 满了不丢：转成排队（调用方决定并告知用户）。
 */
public final class SteerMailbox {

    /** 单会话待生效上限（与 solon-ai 的 {@code SteerMailbox.MAX_BOX_SIZE} 同值）。 */
    public static final int MAX_PER_SESSION = 5;

    /** 单条长度上限（{@code solon-ai} 同值）。 */
    public static final int MAX_TEXT_CHARS = 4096;

    private final Map<SessionKey, Deque<SteerNote>> boxes = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();

    /**
     * 投递一条。
     *
     * @return 落地后的条目；邮箱已满返回 {@code null}（调用方转排队，不是丢弃）
     */
    public SteerNote offer(SessionKey key, String text) {
        if (key == null || text == null || text.isBlank()) return null;
        String clipped = text.length() > MAX_TEXT_CHARS ? text.substring(0, MAX_TEXT_CHARS) : text;
        var note = new SteerNote("st-" + seq.incrementAndGet(), clipped);
        var box = boxes.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (box) {
            if (box.size() >= MAX_PER_SESSION) return null;
            box.addLast(note);
        }
        return note;
    }

    /** 取走该会话所有待注入的补充（保持到达顺序）。 */
    public List<SteerNote> drain(SessionKey key) {
        var box = boxes.get(key);
        if (box == null) return List.of();
        synchronized (box) {
            if (box.isEmpty()) return List.of();
            var out = List.copyOf(box);
            box.clear();
            return out;
        }
    }

    /** 待生效条数（观测/状态栏用）。 */
    public int size(SessionKey key) {
        var box = boxes.get(key);
        if (box == null) return 0;
        synchronized (box) {
            return box.size();
        }
    }

    /** 清空（会话被删除时用）。 */
    public void clear(SessionKey key) {
        boxes.remove(key);
    }
}
