package com.jujin.agent.runtime.run;

import java.util.Map;

/**
 * 把一次已落盘的 run 交给**执行方**的端口。
 *
 * <p>runtime 只定义"是否已持久化排队"这一事实，不认识具体队列、SQL 或 worker。
 * local 没有独立 worker 时使用 {@link #INLINE}，调用方继续用本进程虚拟线程执行；
 * cloud 绑定 durable 队列实现，调用方在 {@link #enqueue(Job)} 返回 {@code true} 后
 * 不再擅自启动执行线程。
 *
 * <p>这不是通用的作业框架：job payload 只允许放**重新构造该领域执行所需的最小字段**。
 * 结果、进度、取消状态仍由 {@link RunStore} 持有。
 */
public interface RunJobDispatch {

    /** 队列中的一条 run job；payload 是稳定、可序列化的领域输入。 */
    record Job(RunId runId, String kind, String accountId, Map<String, String> payload) {
        public Job {
            if (runId == null) throw new IllegalArgumentException("runId 不得为空");
            if (kind == null || kind.isBlank()) throw new IllegalArgumentException("kind 不得为空");
            payload = payload == null ? Map.of() : Map.copyOf(payload);
        }
    }

    /**
     * 尝试把 job 持久化到执行队列。
     *
     * @return {@code true} 表示已交给 durable worker，调用方不得再启动本地执行线程；
     *         {@code false} 表示当前进程没有 durable queue，调用方应回退到 inline 执行
     */
    boolean enqueue(Job job);

    /** local/测试默认实现：没有独立 worker。 */
    RunJobDispatch INLINE = job -> false;
}
