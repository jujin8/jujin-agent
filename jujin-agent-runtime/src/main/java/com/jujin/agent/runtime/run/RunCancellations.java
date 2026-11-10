package com.jujin.agent.runtime.run;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 取消信号的**进程内登记处** —— 回答"这条 run 已经被要求停下了吗"。
 *
 * <h2>为什么需要它（而不是只把状态改成 CANCELLED）</h2>
 * 2026-11-11 的取消语义是"**结果作废**"：状态改成 {@link RunStatus#CANCELLED}，
 * 但正在跑的 DAG 会一路跑完再被丢弃 —— 一次 full 深挖有 27 次 LLM 调用，
 * 用户点了停止之后这些调用照付钱。形态已被接受（S1–S6 都建立在这套 run 契约上），
 * 所以补上"真的停手"。
 *
 * <h2>协作式，不是强杀</h2>
 * 本类只提供**一个可被观察的布尔量**。真正停下靠执行方的协作：图引擎在每个节点边界
 * 问一次（见 {@code TaskGraphDriver}），已经发出的那次 LLM 调用会自然返回。
 * 于是中断粒度是"**最多再跑完当前节点**"，而不是"立刻"—— 这个差别要如实说，
 * 因为把"已经发出去的请求"掐掉既不安全（响应已经计费）也不确定（线程中断在 HTTP 客户端里
 * 行为各异）。
 *
 * <h2>生命周期</h2>
 * <pre>
 * submit → arm(id)          （登记，默认未取消）
 * cancel → cancel(id)       （置位；执行方在下一个节点边界看到）
 * 结束   → clear(id)        （无论成功失败，避免长跑进程里越积越多）
 * </pre>
 *
 * <p><b>为什么要 clear</b>：run 是按天累积的，如果只 arm 不清，进程跑一周就有几千个键 ——
 * 那是内存泄漏，而且下一次同 id（理论上不会，但 id 是字符串）会继承旧旗标。
 * 未 arm 的 id 一律视为"未取消"（{@link #isCancelled} 对未知 id 返回 false）。
 */
public final class RunCancellations {

    private final Map<String, AtomicBoolean> flags = new ConcurrentHashMap<>();

    /** 登记一条 run（默认未取消）。重复登记不重置已有旗标。 */
    public void arm(RunId id) {
        if (id == null) return;
        flags.computeIfAbsent(id.value(), k -> new AtomicBoolean(false));
    }

    /**
     * 请求取消。
     *
     * @return true = 这是**第一次**取消（调用方可据此只记一次日志/只发一次事件）
     */
    public boolean cancel(RunId id) {
        if (id == null) return false;
        var flag = flags.computeIfAbsent(id.value(), k -> new AtomicBoolean(false));
        return flag.compareAndSet(false, true);
    }

    /** 这条 run 是否已被要求停下（未知 id 一律 false —— "没登记"不等于"已取消"）。 */
    public boolean isCancelled(String runId) {
        if (runId == null) return false;
        var flag = flags.get(runId);
        return flag != null && flag.get();
    }

    /** 结束清理（成功、失败、取消都调）。 */
    public void clear(RunId id) {
        if (id == null) return;
        flags.remove(id.value());
    }

    /** 当前登记的条数（测试与巡检用；正常运行时不应持续增长）。 */
    public int size() {
        return flags.size();
    }
}
