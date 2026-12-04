package com.jujin.agent.runtime.event;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.runtime.core.StopReason;

/**
 * 一轮的**唯一事件出口** —— 保证这一轮以恰好一个 {@code finished} 收尾。
 *
 * <h2>为什么要有这一层</h2>
 * 在此之前，{@link AgentLoop} 直接往一个裸 {@code Consumer<AgentEvent>} 上发事件，
 * 而 {@code finished} 由三条 return 各自补一句 {@code emit(...)}。这种写法有两个洞：
 *
 * <ul>
 *   <li><b>漏发</b>：异常从三条 return 之外穿出去（工具抛 {@code Error}、
 *       {@code registry.specs()} 失败、模型响应里取字段 NPE），事件流就是
 *       {@code turn_started} 之后什么都没有。按 {@code finished} 收摊的客户端**永远等下去**，
 *       而服务端日志一切正常 —— 没有任何东西会报错。</li>
 *   <li><b>重发</b>：多一条 early return 就多一次 {@code finished}，客户端按第一个收摊，
 *       后面的正文全丢。这不靠人记住，得靠类型。</li>
 * </ul>
 *
 * <p>两个洞的共同点是：**"这一轮结束了"这件事没有单一归属**。所以把它变成对象 ——
 * 谁想结束这一轮都得经过 {@link #emit} / {@link #finish}，而它们内部只有一个
 * {@code AtomicBoolean}，第二次必然被挡下。
 *
 * <h2>为什么按"轮"而不是按"循环实例"</h2>
 * 不变量是"一次 run 恰好一个 finished"。同一个 {@code AgentLoop} 可能被复用（测试里很常见），
 * 按实例记状态会让第二轮永远发不出 {@code finished}。
 *
 * <h2>与"会话级出口"的分工</h2>
 * 本类只管**一轮之内**。会话级的事（受理、忙时拒绝、排队、暂停）在
 * {@code TurnRunner} / {@code TurnQueue} 里，那一半早就收口了，不需要再造。
 */
public final class RunSink implements Consumer<AgentEvent> {

    private static final Logger LOG = LoggerFactory.getLogger(RunSink.class);

    private final Consumer<AgentEvent> downstream;
    private final AtomicBoolean closed = new AtomicBoolean();

    private RunSink(Consumer<AgentEvent> downstream) {
        this.downstream = downstream == null ? e -> { } : downstream;
    }

    /** 给一轮开一个出口。{@code downstream} 通常是"写会话事件流 + 广播"。 */
    public static RunSink of(Consumer<AgentEvent> downstream) {
        return new RunSink(downstream);
    }

    /** 什么都不做的出口（测试/无观察者时用）。 */
    public static RunSink noop() {
        return new RunSink(e -> { });
    }

    /** 这一轮是否已经收尾。 */
    public boolean closed() {
        return closed.get();
    }

    /**
     * 发一条事件。{@code finished} 走 {@link #finish}，其余原样转发。
     *
     * <p>转发失败（观察者故障）**不影响主流程**：事件出口是旁路，
     * 让它把一轮对话搞死是本末倒置。
     */
    /** {@link Consumer} 契约名，转发到 {@link #emit}（两处都可用，避免调用方为一个名字做类型转换）。 */
    @Override
    public void accept(AgentEvent e) {
        emit(e);
    }

    public void emit(AgentEvent e) {
        if (e == null) return;
        if (e instanceof AgentEvent.Finished f) {
            finish(f);
            return;
        }
        forward(e);
    }

    /**
     * 收尾这一轮 —— **只有第一次生效**。
     *
     * @return {@code true} 表示这次真的发出去了；{@code false} 表示之前已经收过，
     *         本次被丢弃（并记 WARN：这是代码写错了，不是正常路径）
     */
    public boolean finish(AgentEvent.Finished f) {
        if (!closed.compareAndSet(false, true)) {
            LOG.warn("[run-sink] 一轮里出现第二个 finished（{}），已丢弃 —— "
                + "客户端会按第一个收摊，重复的会让后面的正文丢失", f.reason());
            return false;
        }
        forward(f);
        return true;
    }

    /** 便捷入口。 */
    public boolean finish(StopReason reason, int turns, int toolCalls, int toolFailures) {
        return finish(new AgentEvent.Finished(reason, turns, toolCalls, toolFailures));
    }

    /**
     * 兜底收尾 —— 已经收过就什么都不做。
     *
     * <p>给 {@code finally} 用：正常路径早就发过 {@code finished} 了，走到这里还开着
     * 就说明是**异常穿了出去**。这时必须补一条，否则客户端等的是一个永远不会来的结束。
     */
    public void ensureClosed(StopReason reason, int turns, int toolCalls, int toolFailures) {
        if (closed.get()) return;
        LOG.warn("[run-sink] 本轮未正常收尾（发生了什么见上一条异常日志），补发 finished({})", reason);
        finish(reason, turns, toolCalls, toolFailures);
    }

    private void forward(AgentEvent e) {
        try {
            downstream.accept(e);
        } catch (Exception ignored) {
            // 观察者故障不得影响主流程
        }
    }
}
