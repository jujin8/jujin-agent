package com.jujin.agent.runtime.identity;

import java.util.concurrent.Callable;

/**
 * LLM 调用线程上的**账户归属** —— 决定这次调用刷谁的 key。
 *
 * <p>为什么需要它：`LlmClient` 是进程级单例，调用链从分析师/管理器/聊天循环一路下沉到
 * HTTP 传输层，那里没有任何账户参数；而每层都加参数会改几十个签名。这里用一个显式、
 * **有界**的线程上下文补这一跳。
 *
 * <p>为什么是 ThreadLocal 而不是 {@link RequestContext} 的 ScopedValue：
 * <ul>
 *   <li>ScopedValue 不会自动进入 `ExecutorService` / `ThreadPoolExecutor` 的工作线程；</li>
 *   <li>`InheritableThreadLocal` 会让池线程静默继承"创建它的那次请求"的账户，
 *       跨任务串味比缺失更糟。</li>
 * </ul>
 * 因此只有明确列出的执行边界可以 {@link #open(String)}，并且必须 try/finally 关闭。
 * 没有绑定 = 用全局 key（回放/回测也走这条，不花某个用户的额度）。
 */
public final class LlmAccountContext {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private LlmAccountContext() {}

    /**
     * 在账户作用域内执行；{@code accountId} 为空时是 no-op。
     * 可嵌套：close 恢复上一层的值。
     */
    public static Scope open(String accountId) {
        String previous = CURRENT.get();
        if (accountId == null || accountId.isBlank()) {
            return new Scope(null, false);
        }
        CURRENT.set(accountId);
        return new Scope(previous, true);
    }

    /** 当前线程归属的账户；未绑定返回 null（= 用全局 key）。 */
    public static String currentOrNull() {
        return CURRENT.get();
    }

    /** 给线程池提交用：捕获当前值，在任务里重新绑定。 */
    public static Runnable wrap(Runnable task) {
        String captured = CURRENT.get();
        return () -> {
            try (var ignored = open(captured)) { task.run(); }
        };
    }

    /** 给线程池提交用：捕获当前值，在任务里重新绑定。 */
    public static <T> Callable<T> wrap(Callable<T> task) {
        String captured = CURRENT.get();
        return () -> {
            try (var ignored = open(captured)) { return task.call(); }
        };
    }

    /** close 时恢复上一层的值（没有上一层就清掉，避免池线程残留）。 */
    public static final class Scope implements AutoCloseable {
        private final String previous;
        private final boolean active;

        private Scope(String previous, boolean active) {
            this.previous = previous;
            this.active = active;
        }

        @Override public void close() {
            if (!active) return;
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }
}
