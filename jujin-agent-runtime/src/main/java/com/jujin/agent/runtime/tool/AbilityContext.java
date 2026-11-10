package com.jujin.agent.runtime.tool;

import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/**
 * 能力的运行上下文 —— **唯一**允许影响"工具怎么生成"的东西。
 *
 * <p>只放三样身份信息（账户 id / 显示名 / 市场）+ 一个**可选的事件出口**。
 * 身份信息都是值类型：runtime 是最底层，不该知道账户体系长什么样。
 *
 * <p><b>事件出口为什么在这里</b>：有些能力是**长任务**（深挖诊断 2–5 分钟，几十个节点）。
 * 没有进度，用户体验就是"卡住" —— 旧路靠前端订阅一条独立 SSE 解决，
 * 那意味着"进度"这件事只有网页端拿得到，TUI 拿不到。
 *
 * <p>把出口下放到上下文，任何能力都能报进度，任何客户端（Web / TUI / 日志）
 * 都从**同一条会话事件流**看到它。参数只用 {@code type + data}，
 * 不引 SSE、不引 HTTP —— runtime 仍然零依赖。
 */
public record AbilityContext(String accountId, String accountName, String market,
                             EventSink events, BooleanSupplier cancelled) {

    /**
     * 进度事件出口。实现方可忽略（不需要进度的场景传 {@link #NOOP}）。
     *
     * @param type 事件类型（如 {@code diagnosis_node}）
     * @param data 载荷（只放值类型）
     */
    @FunctionalInterface
    public interface EventSink extends BiConsumer<String, Map<String, Object>> {
        /** 丢弃所有事件（默认）。 */
        EventSink NOOP = (type, data) -> { };
    }

    public AbilityContext {
        Objects.requireNonNull(accountId, "accountId");
        if (accountName == null) accountName = accountId;
        if (market == null) market = "CN";
        if (events == null) events = EventSink.NOOP;
        if (cancelled == null) cancelled = () -> false;
    }

    /** 兼容"无取消信号"的构造（取消对短任务无意义）。 */
    public AbilityContext(String accountId, String accountName, String market, EventSink events) {
        this(accountId, accountName, market, events, () -> false);
    }

    /**
     * 本地账户上下文。
     *
     * <p>账户 id 必须与 {@code com.jujin.agent.storage.AccountContext.LOCAL_ID} 保持一致 ——
     * 本模块（runtime）刻意不依赖 data 模块（只有 freeway-commons + slf4j），
     * 所以这里只能写字面量。改账户 id 时两处一起改。
     */
    public static AbilityContext local(String market) {
        return new AbilityContext("local", "local", market, EventSink.NOOP, () -> false);
    }

    /** 换一个事件出口（其余不变）。 */
    public AbilityContext withEvents(EventSink sink) {
        return new AbilityContext(accountId, accountName, market, sink, cancelled);
    }

    /**
     * 是否已被请求中止。
     *
     * <p>**长任务必须轮询它**（回测逐日、诊断逐节点）。没有这个信号，
     * `/api/sessions/{id}/interrupt` 对长任务就是空操作 —— 用户按了"停止"，
     * 机器还在跑几分钟。
     */
    public boolean isCancelled() {
        return cancelled.getAsBoolean();
    }
}
