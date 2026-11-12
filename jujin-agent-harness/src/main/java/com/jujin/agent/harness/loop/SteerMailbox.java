package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.core.SteerNote;
import com.jujin.agent.runtime.session.SessionKey;

import java.util.List;

/**
 * 每会话一个**有界邮箱** —— 一轮跑着的时候用户补充的话先放这儿。
 *
 * <p>不是队列：邮箱是"这一轮中途要并进去的上下文"，队列是"下一轮要跑的输入"。
 * 本地实现内存，cloud 实现共享 Postgres；调用面不变。
 */
public final class SteerMailbox {

    public static final int MAX_PER_SESSION = 5;
    public static final int MAX_TEXT_CHARS = 4096;

    private final SteerMailboxBackend backend;

    public SteerMailbox() {
        this(new InMemorySteerMailboxBackend());
    }

    public SteerMailbox(SteerMailboxBackend backend) {
        this.backend = backend == null ? new InMemorySteerMailboxBackend() : backend;
    }

    /** @return 落地后的条目；邮箱已满返回 {@code null}（调用方转排队，不是丢弃） */
    public SteerNote offer(SessionKey key, String text) {
        return backend.offer(key, text);
    }

    /** 取走该会话所有待注入的补充（保持到达顺序）。 */
    public List<SteerNote> drain(SessionKey key) {
        return backend.drain(key);
    }

    public int size(SessionKey key) {
        return backend.size(key);
    }

    public void clear(SessionKey key) {
        backend.clear(key);
    }
}
